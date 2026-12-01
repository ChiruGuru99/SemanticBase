package com.semanticbase.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

@Component
public class TenantResolver {

    private final SecurityProperties properties;

    public TenantResolver(SecurityProperties properties) {
        this.properties = properties;
    }

    public String currentTenant() {
        if (!properties.enabled()) {
            return TenantId.requireValid(properties.developmentTenant());
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof Jwt jwt)) {
            throw new AccessDeniedException("Authenticated JWT required");
        }

        Object claim = jwt.getClaim(properties.tenantClaim());
        if (!(claim instanceof String tenantClaim)) {
            throw new AccessDeniedException("JWT tenant claim is missing or is not a string");
        }
        try {
            return TenantId.requireValid(tenantClaim);
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("JWT tenant claim is invalid", e);
        }
    }
}
