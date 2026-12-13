package org.reconan.transform.impl;

import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberToCarrierMapper;
import com.google.i18n.phonenumbers.PhoneNumberToTimeZonesMapper;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat;
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber;
import com.google.i18n.phonenumbers.geocoding.PhoneNumberOfflineGeocoder;
import org.reconan.model.Entity;
import org.reconan.model.EntityType;
import org.reconan.transform.Transform;
import org.reconan.transform.TransformException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Phone number lookup using Google's libphonenumber (works offline, no API key needed).
 * Finds the country, region/city, line type (mobile, fixed line…), the original carrier,
 * the time zones and the standard formats of the number.
 * Note: the carrier is the one the number range was first assigned to; a number moved
 * to another carrier (number portability) still shows the original one.
 */
public class PhoneLookupTransform implements Transform {

    private final PhoneNumberUtil util = PhoneNumberUtil.getInstance();
    private final PhoneNumberOfflineGeocoder geocoder = PhoneNumberOfflineGeocoder.getInstance();
    private final PhoneNumberToCarrierMapper carrierMapper = PhoneNumberToCarrierMapper.getInstance();
    private final PhoneNumberToTimeZonesMapper timeZoneMapper = PhoneNumberToTimeZonesMapper.getInstance();

    @Override public String     getName()       { return "Phone Number Lookup"; }
    @Override public EntityType getInputType()  { return EntityType.PHONE; }
    @Override public EntityType getOutputType() { return EntityType.ORGANIZATION; }

    @Override
    public List<Entity> execute(Entity input) throws TransformException {
        String raw = input.getValue() == null ? "" : input.getValue().trim();
        if (raw.startsWith("00")) raw = "+" + raw.substring(2); // 00212... -> +212...
        if (!raw.startsWith("+"))
            throw new TransformException(
                "Use the international format with the country code, e.g. +212612345678 or +14155552671", null);

        PhoneNumber number;
        try {
            number = util.parse(raw, "ZZ"); // "ZZ" = unknown region: the number must contain its country code
        } catch (NumberParseException e) {
            throw new TransformException("Not a valid phone number: '" + input.getValue() + "' (" + e.getMessage() + ")", e);
        }

        boolean valid = util.isValidNumber(number);
        input.addProperty("valid", String.valueOf(valid));
        input.addProperty("country_code", "+" + number.getCountryCode());
        input.addProperty("e164", util.format(number, PhoneNumberFormat.E164));
        input.addProperty("international", util.format(number, PhoneNumberFormat.INTERNATIONAL));

        String region = util.getRegionCodeForNumber(number);
        if (region != null && !"ZZ".equals(region)) {
            input.addProperty("region_code", region);
            input.addProperty("country", Locale.of("", region).getDisplayCountry(Locale.ENGLISH));
            input.addProperty("national", util.format(number, PhoneNumberFormat.NATIONAL));
        }

        if (!valid) {
            input.addProperty("note", util.isPossibleNumber(number)
                    ? "possible length, but not an assigned number range"
                    : "impossible number (wrong length)");
            return List.of();
        }

        input.addProperty("line_type", prettyType(util.getNumberType(number)));

        String location = geocoder.getDescriptionForNumber(number, Locale.ENGLISH);
        if (!location.isBlank()) input.addProperty("location", location);

        List<String> zones = timeZoneMapper.getTimeZonesForNumber(number);
        if (!zones.isEmpty() && !zones.contains(PhoneNumberToTimeZonesMapper.getUnknownTimeZone()))
            input.addProperty("time_zones", String.join(", ", zones));

        List<Entity> results = new ArrayList<>();
        String carrier = carrierMapper.getNameForNumber(number, Locale.ENGLISH);
        if (!carrier.isBlank()) {
            input.addProperty("carrier", carrier);
            Entity org = new Entity(EntityType.ORGANIZATION, carrier);
            org.addProperty("role", "telecom carrier");
            if (region != null) org.addProperty("country", region);
            org.addProperty("source", "libphonenumber");
            results.add(org);
        }
        return results;
    }

    /** MOBILE -> "Mobile", FIXED_LINE_OR_MOBILE -> "Fixed line or mobile". */
    private static String prettyType(PhoneNumberUtil.PhoneNumberType type) {
        String s = type.name().replace('_', ' ').toLowerCase();
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}