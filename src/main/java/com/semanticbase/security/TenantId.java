package com.semanticbase.security;

public final class TenantId {

    private static final int MAX_LENGTH = 64;

    private TenantId() {
    }

    public static String requireValid(String value) {
        if (value == null || value.isBlank() || !value.equals(value.trim())) {
            throw new IllegalArgumentException("tenant ID must be a non-blank string without surrounding whitespace");
        }
        if (value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("tenant ID exceeds " + MAX_LENGTH + " characters");
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new IllegalArgumentException("tenant ID contains control characters");
            }
        }
        return value;
    }
}
