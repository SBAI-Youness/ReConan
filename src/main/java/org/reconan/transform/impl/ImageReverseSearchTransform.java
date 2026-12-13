package org.reconan.transform.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.reconan.config.OsintConfig;
import org.reconan.model.Entity;
import org.reconan.model.EntityType;
import org.reconan.transform.Transform;
import org.reconan.transform.TransformException;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Reverse image search with Google Lens, through SerpApi (needs SERPAPI_API_KEY in .env;
 * SerpApi's free plan gives 250 searches a month, no billing account needed).
 * <p>
 * A local image is first uploaded to SerpApi's own Image API, which returns an image_id that
 * expires after 10 minutes (the image is not put on a public image host). An image whose value
 * is an http(s) URL is passed to Google Lens by its address.
 * <p>
 * Results: what Google recognises in the image, related searches, and new URL bubbles for the
 * web pages showing the same or a similar image (exact matches first).
 */
public class ImageReverseSearchTransform implements Transform {

    private static final String UPLOAD_URL = "https://serpapi.com/image";
    private static final String SEARCH_URL = "https://serpapi.com/search.json";
    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    /** Limits how many new bubbles one search can add, to keep the graph readable. */
    private static final int MAX_RESULTS = 10;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String uploadUrl;
    private final String searchUrl;

    public ImageReverseSearchTransform() {
        this(UPLOAD_URL, SEARCH_URL);
    }

    /** For tests: send requests to another server. */
    ImageReverseSearchTransform(String uploadUrl, String searchUrl) {
        this.uploadUrl = uploadUrl;
        this.searchUrl = searchUrl;
    }

    @Override public String     getName()       { return "Reverse Image Search (Google Lens)"; }
    @Override public EntityType getInputType()  { return EntityType.IMAGE; }
    @Override public EntityType getOutputType() { return EntityType.URL; }

    @Override
    public List<Entity> execute(Entity input) throws TransformException {
        String key = OsintConfig.SERPAPI_KEY;
        if (key == null || key.isBlank() || key.startsWith("your_"))
            throw new TransformException("SERPAPI_API_KEY not set in .env", null);

        String value = input.getValue() == null ? "" : input.getValue().trim();
        JsonNode root;
        try {
            String imageParam;
            if (value.startsWith("http://") || value.startsWith("https://")) {
                imageParam = "url=" + enc(value);
            } else {
                imageParam = "image_id=" + enc(uploadImage(Path.of(value), key));
            }

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(searchUrl + "?engine=google_lens&hl=en&" + imageParam + "&api_key=" + enc(key)))
                    .timeout(Duration.ofSeconds(90))
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            root = json.readTree(resp.body());
        } catch (TransformException e) {
            throw e;
        } catch (Exception e) {
            throw new TransformException("Reverse image search failed for " + input + ": " + e.getMessage(), e);
        }

        if (root.has("error")) {
            String error = root.path("error").asText();
            // "no results" is reported as an error by SerpApi: treat it as an empty result
            if (error.toLowerCase(Locale.ROOT).contains("hasn't returned any results")) {
                input.addProperty("matches_found", "0");
                return List.of();
            }
            throw new TransformException("SerpApi: " + error, null);
        }

        // --- Properties on the image bubble
        JsonNode matches = root.path("visual_matches");
        int exact = 0;
        Set<String> sources = new LinkedHashSet<>();
        for (JsonNode m : matches) {
            if (m.path("exact_matches").asBoolean(false)) exact++;
            String s = m.path("source").asText("");
            if (!s.isEmpty() && sources.size() < 8) sources.add(s);
        }
        input.addProperty("matches_found", String.valueOf(matches.size()));
        input.addProperty("exact_matches", String.valueOf(exact));
        if (!sources.isEmpty()) input.addProperty("top_sources", String.join(", ", sources));

        String recognised = firstText(root.path("knowledge_graph"), "title");
        if (!recognised.isEmpty()) input.addProperty("recognised_as", recognised);

        List<String> related = new ArrayList<>();
        for (JsonNode r : root.path("related_content")) {
            String q = r.path("query").asText("");
            if (!q.isEmpty() && related.size() < 6) related.add(q);
        }
        if (!related.isEmpty()) input.addProperty("related_searches", String.join(", ", related));

        // --- New bubbles: pages showing the image (exact matches first)
        List<Entity> results = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (boolean wantExact : new boolean[]{true, false}) {
            for (JsonNode m : matches) {
                if (results.size() >= MAX_RESULTS) break;
                if (m.path("exact_matches").asBoolean(false) != wantExact) continue;
                String link = m.path("link").asText("");
                if (link.isEmpty() || !seen.add(link)) continue;

                Entity e = new Entity(EntityType.URL, link);
                e.addProperty("role", "page showing the image");
                e.addProperty("match", wantExact ? "exact" : "visually similar");
                String title = m.path("title").asText("");
                if (!title.isEmpty()) e.addProperty("title", title);
                String source = m.path("source").asText("");
                if (!source.isEmpty()) e.addProperty("site", source);
                String image = m.path("image").asText("");
                if (!image.isEmpty()) e.addProperty("image_url", image);
                e.addProperty("source", "google_lens");
                results.add(e);
            }
        }
        return results;
    }

    /** Uploads a local image to SerpApi's Image API and returns its temporary image_id. */
    private String uploadImage(Path path, String key) throws Exception {
        if (!Files.isRegularFile(path))
            throw new TransformException("Image file not found: " + path + " (was it moved or deleted?)", null);
        long size = Files.size(path);
        if (size > MAX_FILE_BYTES)
            throw new TransformException(String.format(Locale.ROOT,
                    "Image is too large (%.1f MB). The limit is 20 MB: resize or compress it first.",
                    size / 1024.0 / 1024.0), null);

        // multipart/form-data body with two parts: "image" (the file) and "api_key"
        String boundary = "----ReConan" + UUID.randomUUID();
        String fileName = path.getFileName().toString().replace("\"", "");
        String mime = Files.probeContentType(path);
        if (mime == null || !mime.startsWith("image/")) mime = "application/octet-stream";

        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"api_key\"\r\n\r\n"
                + key + "\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: " + mime + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(Files.readAllBytes(path));
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(uploadUrl))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(90))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());

        JsonNode root;
        try {
            root = json.readTree(resp.body());
        } catch (Exception e) {
            throw new TransformException("Image upload failed (HTTP " + resp.statusCode() + ")", e);
        }
        if (root.has("error"))
            throw new TransformException("SerpApi image upload: " + root.path("error").asText(), null);
        String imageId = root.path("image_id").asText("");
        if (imageId.isEmpty())
            throw new TransformException("Image upload failed: no image_id returned (HTTP " + resp.statusCode() + ")", null);
        return imageId;
    }

    /** knowledge_graph can be an object or a list of objects. */
    private static String firstText(JsonNode node, String field) {
        JsonNode n = node.isArray() ? node.path(0) : node;
        return n.path(field).asText("").trim();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
