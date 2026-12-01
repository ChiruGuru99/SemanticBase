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
        return exactKey(tenantId, 0L, query);
    }

    static String exactKey(String tenantId, long generation, String query) {
        return PREFIX + ":exact:" + tenantKey(tenantId)
                + ":" + generation + ":" + sha256(normalize(query));
    }

    static String semanticListKey(String tenantId) {
        return semanticListKey(tenantId, 0L);
    }

    static String semanticListKey(String tenantId, long generation) {
        return PREFIX + ":semantic:" + tenantKey(tenantId) + ":" + generation;
    }

    static String exactKeyPattern(String tenantId, long generation) {
        return PREFIX + ":exact:" + tenantKey(tenantId) + ":" + generation + ":*";
    }

    static String exactTenantPattern(String tenantId) {
        return PREFIX + ":exact:" + tenantKey(tenantId) + ":*";
    }

    static String semanticTenantPattern(String tenantId) {
        return PREFIX + ":semantic:" + tenantKey(tenantId) + ":*";
    }

    private static String tenantKey(String tenantId) {
        return sha256(tenantId == null ? "" : tenantId);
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
