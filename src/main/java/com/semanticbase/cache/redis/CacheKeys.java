package com.semanticbase.cache.redis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

final class CacheKeys {

    private static final String PREFIX = "sb:cache";
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private CacheKeys() {}

    static String normalize(String query) {
        if (query == null) return "";
        return WHITESPACE.matcher(query.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }

    static String exactKey(String tenantId, String query) {
        return PREFIX + ":exact:" + tenantId + ":" + sha256(normalize(query));
    }

    static String semanticListKey(String tenantId) {
        return PREFIX + ":semantic:" + tenantId;
    }

    static String exactKeyPattern(String tenantId) {
        return PREFIX + ":exact:" + escapeGlob(tenantId) + ":*";
    }

    private static String escapeGlob(String value) {
        if (value == null) return "";
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
