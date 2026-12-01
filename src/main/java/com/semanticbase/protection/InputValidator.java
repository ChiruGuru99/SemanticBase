package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class InputValidator {
    private final ProtectionProperties properties;

    public InputValidator(ProtectionProperties properties) {
        this.properties = properties;
    }

    public String tenant(String tenant) {
        return bounded("tenantId", tenant, properties.getChat().getMaxTenantChars());
    }

    public String user(String user) {
        return bounded("user", user, properties.getChat().getMaxUserChars());
    }

    public String query(String query) {
        if (query == null || query.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "query must not be blank");
        }
        return bounded("query", query, properties.getChat().getMaxQueryChars());
    }

    private String bounded(String field, String value, int maximum) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty() || normalized.length() > maximum) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    field + " must contain 1 to " + maximum + " characters");
        }
        if (normalized.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " contains an invalid character");
        }
        return normalized;
    }
}
