package com.semanticbase.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("semanticbase.security")
public record SecurityProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("tenant_id") String tenantClaim,
        String audience,
        String issuerUri,
        String jwkSetUri,
        @DefaultValue("test") String developmentTenant,
        @DefaultValue("SCOPE_monitoring.read") String monitoringAuthority
) {
}
