package org.reconan.transform.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.reconan.model.Entity;
import org.reconan.model.EntityType;
import org.reconan.transform.Transform;
import org.reconan.transform.TransformException;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * WHOIS lookup for domains. No API key needed.
 * <ol>
 *   <li><b>RDAP</b> first (the modern, JSON-based WHOIS): IANA's official list gives the registry's
 *       RDAP server for the domain's TLD. When the registry links to the registrar's own RDAP server,
 *       that answer is read too, for the registrant's details.</li>
 *   <li><b>Classic WHOIS</b> (text over TCP port 43) as a fallback, for TLDs without RDAP
 *       (many country domains, e.g. .ma): whois.iana.org gives the TLD's WHOIS server, then that
 *       server is asked about the domain.</li>
 * </ol>
 */
public class WhoisTransform implements Transform {

    /** IANA's official list of RDAP servers per TLD. */
    private static final String RDAP_BOOTSTRAP = "https://data.iana.org/rdap/dns.json";
    private static JsonNode bootstrap; // downloaded once, shared by all lookups
    private static final String IANA_WHOIS = "whois.iana.org";
    private static final int WHOIS_PORT = 43;
    private static final int TIMEOUT_MS = 15_000;

    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ObjectMapper json = new ObjectMapper();

    @Override public String     getName()       { return "WHOIS Lookup"; }
    @Override public EntityType getInputType()  { return EntityType.DOMAIN; }
    @Override public EntityType getOutputType() { return EntityType.ORGANIZATION; }

    /** Everything we collect, whichever source (RDAP or classic WHOIS) it came from. */
    private static class WhoisData {
        String source, created, expires, updated, status;
        String registrar, registrarIanaId, abuseEmail;
        String registrantOrg, registrantCountry;
        final Set<String> nameServers = new LinkedHashSet<>();
        boolean registrantRedacted;
    }

    @Override
    public List<Entity> execute(Entity input) throws TransformException {
        String domain = normalizeDomain(input.getValue());
        if (domain.isEmpty() || !domain.contains(".") || domain.contains(" "))
            throw new TransformException("Not a valid domain: '" + input.getValue() + "' (e.g. example.com)", null);

        WhoisData data;
        try {
            data = lookupRdap(domain);                 // null = this TLD has no RDAP server
            if (data == null) data = lookupPort43(domain);
        } catch (TransformException e) {
            throw e;
        } catch (Exception e) {
            throw new TransformException("WHOIS lookup failed for " + domain + ": " + e.getMessage(), e);
        }

        if (data.source.endsWith("not found")) {
            input.addProperty("whois_status", "not registered (no record at the registry)");
            return List.of();
        }
        return applyResults(input, data);
    }

    // ------------------------------------------------------------------ RDAP

    /** Returns the data, a "not found" result, or null when the TLD has no RDAP server. */
    private WhoisData lookupRdap(String domain) throws Exception {
        String tld = domain.substring(domain.lastIndexOf('.') + 1);
        String baseUrl = rdapServerFor(tld);
        if (baseUrl == null) return null;

        HttpResponse<String> resp = get(baseUrl + "domain/" + domain);

        WhoisData data = new WhoisData();
        if (resp.statusCode() == 404) {
            data.source = "rdap: not found";
            return data;
        }
        if (resp.statusCode() == 429)
            throw new TransformException("The ." + tld + " registry is rate-limiting requests, try again in a minute", null);
        if (resp.statusCode() != 200)
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + resp.uri().getHost());

        JsonNode registry = json.readTree(resp.body());
        data.source = "RDAP (" + resp.uri().getHost() + ")";

        for (JsonNode event : registry.path("events")) {
            String date = shortDate(event.path("eventDate").asText());
            switch (event.path("eventAction").asText()) {
                case "registration" -> data.created = date;
                case "expiration"   -> data.expires = date;
                case "last changed" -> data.updated = date;
                default -> { }
            }
        }
        data.status = joinTexts(registry.path("status"));
        for (JsonNode ns : registry.path("nameservers")) {
            String name = cleanHost(ns.path("ldhName").asText(""));
            if (!name.isEmpty()) data.nameServers.add(name);
        }

        JsonNode registrar = findEntityByRole(registry.path("entities"), "registrar");
        if (registrar != null) {
            data.registrar = vcardValue(registrar, "fn");
            for (JsonNode id : registrar.path("publicIds")) {
                if (id.path("type").asText().contains("IANA")) data.registrarIanaId = id.path("identifier").asText();
            }
            JsonNode abuse = findEntityByRole(registrar.path("entities"), "abuse");
            if (abuse != null) data.abuseEmail = vcardValue(abuse, "email");
        }

        // The registrar's own RDAP server usually holds the registrant (best effort)
        JsonNode registrant = null;
        String relatedUrl = findRelatedRdapLink(registry);
        if (relatedUrl != null) {
            try {
                HttpResponse<String> related = get(relatedUrl);
                if (related.statusCode() == 200)
                    registrant = findEntityByRole(json.readTree(related.body()).path("entities"), "registrant");
            } catch (Exception e) {
                System.err.println("[" + getName() + "] Registrar RDAP unavailable: " + e.getMessage());
            }
        }
        if (registrant == null) registrant = findEntityByRole(registry.path("entities"), "registrant");

        if (registrant != null) {
            data.registrantCountry = vcardAddressCountry(registrant);
            String org = vcardValue(registrant, "org");
            if (!isUseful(org)) org = vcardValue(registrant, "fn");
            data.registrantOrg = org;
            data.registrantRedacted = !isUseful(org);
        }
        return data;
    }

    /**
     * Finds the RDAP server of a TLD in IANA's official list (downloaded once, then kept in memory).
     * Returns null when the TLD has no RDAP server.
     */
    private String rdapServerFor(String tld) throws Exception {
        synchronized (WhoisTransform.class) {
            if (bootstrap == null) {
                try {
                    HttpResponse<String> resp = get(RDAP_BOOTSTRAP);
                    if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
                    bootstrap = json.readTree(resp.body());
                } catch (Exception e) {
                    // Without the list we can't use RDAP: fall back to classic WHOIS for this lookup
                    System.err.println("[" + getName() + "] RDAP server list unavailable (" + e.getMessage() + "), using classic WHOIS");
                    return null;
                }
            }
        }
        for (JsonNode service : bootstrap.path("services")) {
            for (JsonNode t : service.path(0)) {
                if (tld.equalsIgnoreCase(t.asText())) {
                    String chosen = null;
                    for (JsonNode url : service.path(1)) {          // prefer an https server
                        String u = url.asText();
                        if (chosen == null || u.startsWith("https://")) chosen = u;
                        if (u.startsWith("https://")) break;
                    }
                    if (chosen == null) return null;
                    return chosen.endsWith("/") ? chosen : chosen + "/";
                }
            }
        }
        return null;
    }

    private HttpResponse<String> get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/rdap+json, application/json")
                .header("User-Agent", "ReConan-OSINT")
                .timeout(Duration.ofSeconds(20))
                .GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    // ------------------------------------------------------- Classic WHOIS (port 43)

    private WhoisData lookupPort43(String domain) throws Exception {
        String tld = domain.substring(domain.lastIndexOf('.') + 1);

        // 1. Ask IANA which server handles this TLD
        String server = null;
        for (String line : query(IANA_WHOIS, tld).split("\\R")) {
            String l = line.trim().toLowerCase(Locale.ROOT);
            if (l.startsWith("refer:") || l.startsWith("whois:")) {
                server = line.substring(line.indexOf(':') + 1).trim();
                if (!server.isEmpty()) break;
            }
        }
        if (server == null || server.isEmpty())
            throw new TransformException("No WHOIS or RDAP server exists for ." + tld + " domains", null);

        // 2. Ask that server about the domain
        // DENIC (.de) only lists name servers and dates when asked with its "-T dn,ace" flag
        String question = server.equalsIgnoreCase("whois.denic.de") ? "-T dn,ace " + domain : domain;
        String text = query(server, question);
        WhoisData data = new WhoisData();
        data.source = "WHOIS (" + server + ")";

        Set<String> statuses = new LinkedHashSet<>();
        for (String line : text.split("\\R")) {
            int colon = line.indexOf(':');
            if (colon <= 0 || line.trim().startsWith("%") || line.trim().startsWith("#")) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if (value.isEmpty()) continue;

            switch (key) {
                case "creation date", "created", "created on", "registered on", "registration time", "created date"
                        -> data.created = firstNonNull(data.created, shortDate(value));
                case "registry expiry date", "registrar registration expiration date", "expiration date",
                     "expiry date", "expires", "expires on", "paid-till", "expiration time"
                        -> data.expires = firstNonNull(data.expires, shortDate(value));
                case "updated date", "last updated", "last modified", "changed", "last-update", "modified"
                        -> data.updated = firstNonNull(data.updated, shortDate(value));
                case "registrar", "sponsoring registrar", "registrar name"
                        -> data.registrar = firstNonNull(data.registrar, value);
                case "registrar iana id" -> data.registrarIanaId = firstNonNull(data.registrarIanaId, value);
                case "registrar abuse contact email" -> data.abuseEmail = firstNonNull(data.abuseEmail, value);
                case "name server", "nserver", "nameserver", "name servers"
                        -> data.nameServers.add(cleanHost(value.split("\\s+")[0]));
                case "domain status", "status", "state" -> statuses.add(value.split("\\s+")[0]);
                case "registrant organization", "registrant organisation", "registrant", "org", "registrant name"
                        -> data.registrantOrg = firstNonNull(data.registrantOrg, value);
                case "registrant country", "registrant country code", "country"
                        -> data.registrantCountry = firstNonNull(data.registrantCountry, value);
                default -> { }
            }
        }
        data.status = String.join(", ", statuses);
        data.registrantRedacted = !isUseful(data.registrantOrg);

        // Nothing recognised + a "not found" message = the domain isn't registered
        boolean nothingParsed = data.created == null && data.registrar == null && data.nameServers.isEmpty();
        String lower = text.toLowerCase(Locale.ROOT);
        if (nothingParsed && (lower.contains("no match") || lower.contains("not found") || lower.contains("no entries found")
                || lower.contains("no data found") || lower.contains("no object found") || lower.contains("status: free")
                || lower.contains("available for registration"))) {
            data.source = "whois: not found";
        }
        return data;
    }

    /** Sends one query to a WHOIS server (TCP port 43) and returns the whole text answer. */
    private static String query(String server, String question) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(server, WHOIS_PORT), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            out.write((question + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------ Results

    /** Writes the collected data onto the domain bubble and creates the new bubbles. */
    private List<Entity> applyResults(Entity input, WhoisData d) {
        input.addProperty("whois_source", d.source);
        if (d.created != null) input.addProperty("created", d.created);
        if (d.expires != null) input.addProperty("expires", d.expires);
        if (d.updated != null) input.addProperty("updated", d.updated);
        if (d.status != null && !d.status.isEmpty()) input.addProperty("domain_status", d.status);
        if (!d.nameServers.isEmpty()) input.addProperty("name_servers", String.join(", ", d.nameServers));
        if (isUseful(d.registrantCountry)) input.addProperty("registrant_country", d.registrantCountry);

        List<Entity> results = new ArrayList<>();

        if (isUseful(d.registrar)) {
            input.addProperty("registrar", d.registrar);
            Entity org = new Entity(EntityType.ORGANIZATION, d.registrar);
            org.addProperty("role", "registrar");
            if (d.registrarIanaId != null) org.addProperty("iana_id", d.registrarIanaId);
            org.addProperty("source", "whois");
            results.add(org);
        }

        if (isUseful(d.abuseEmail) && d.abuseEmail.contains("@")) {
            input.addProperty("abuse_email", d.abuseEmail);
            Entity email = new Entity(EntityType.EMAIL, d.abuseEmail.toLowerCase(Locale.ROOT));
            email.addProperty("role", "registrar abuse contact");
            email.addProperty("source", "whois");
            results.add(email);
        }

        if (!d.registrantRedacted) {
            input.addProperty("registrant", d.registrantOrg);
            boolean sameAsRegistrar = d.registrantOrg.equalsIgnoreCase(d.registrar == null ? "" : d.registrar);
            if (!sameAsRegistrar) {
                Entity owner = new Entity(EntityType.ORGANIZATION, d.registrantOrg);
                owner.addProperty("role", "registrant");
                if (isUseful(d.registrantCountry)) owner.addProperty("country", d.registrantCountry);
                owner.addProperty("source", "whois");
                results.add(owner);
            }
        } else {
            input.addProperty("registrant", "hidden / redacted for privacy");
        }
        return results;
    }

    // ------------------------------------------------------------ Helpers

    /** "https://www.Example.com/page" -> "example.com". */
    static String normalizeDomain(String value) {
        String d = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        d = d.replaceFirst("^[a-z]+://", "");
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        if (d.startsWith("www.")) d = d.substring(4);
        if (d.endsWith(".")) d = d.substring(0, d.length() - 1);
        return d;
    }

    /** "DNS0.BBC.CO.UK." -> "dns0.bbc.co.uk". */
    private static String cleanHost(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /** Keeps only YYYY-MM-DD when the value starts with an ISO date; otherwise returns it as is. */
    private static String shortDate(String value) {
        return value != null && value.matches("^\\d{4}-\\d{2}-\\d{2}.*") ? value.substring(0, 10) : value;
    }

    private static String findRelatedRdapLink(JsonNode root) {
        for (JsonNode link : root.path("links")) {
            if ("related".equals(link.path("rel").asText())
                    && link.path("type").asText().contains("rdap")
                    && link.path("href").asText().startsWith("https://")) {
                return link.path("href").asText();
            }
        }
        return null;
    }

    private static JsonNode findEntityByRole(JsonNode entities, String role) {
        for (JsonNode entity : entities) {
            for (JsonNode r : entity.path("roles")) {
                if (role.equals(r.asText())) return entity;
            }
        }
        return null;
    }

    /** Reads a simple text field (fn, org, email…) from an RDAP entity's vCard. */
    private static String vcardValue(JsonNode entity, String field) {
        for (JsonNode prop : entity.path("vcardArray").path(1)) {
            if (field.equals(prop.path(0).asText())) {
                JsonNode value = prop.path(3);
                return value.isArray() ? joinTexts(value) : value.asText("").trim();
            }
        }
        return null;
    }

    /** Country of a vCard address: the "cc" parameter, or the last part of the address. */
    private static String vcardAddressCountry(JsonNode entity) {
        for (JsonNode prop : entity.path("vcardArray").path(1)) {
            if ("adr".equals(prop.path(0).asText())) {
                String cc = prop.path(1).path("cc").asText("");
                if (!cc.isEmpty()) return cc;
                JsonNode parts = prop.path(3);
                if (parts.isArray() && parts.size() >= 7) return parts.get(6).asText("").trim();
            }
        }
        return null;
    }

    private static String joinTexts(JsonNode array) {
        List<String> parts = new ArrayList<>();
        for (JsonNode n : array) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) parts.add(s);
        }
        return String.join(", ", parts);
    }

    private static String firstNonNull(String current, String candidate) {
        return current != null ? current : candidate;
    }

    private static boolean isUseful(String value) {
        if (value == null || value.isBlank()) return false;
        String v = value.toUpperCase(Locale.ROOT);
        return !v.contains("REDACTED") && !v.contains("PRIVACY") && !v.contains("NOT DISCLOSED")
                && !v.contains("DATA PROTECTED") && !v.contains("WITHHELD");
    }
}