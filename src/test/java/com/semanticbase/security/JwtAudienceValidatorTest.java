package com.semanticbase.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JwtAudienceValidatorTest {

    private final JwtAudienceValidator validator = new JwtAudienceValidator("semanticbase-api");

    @Test
    void acceptsStringOrListAudienceContainingConfiguredAudience() {
        assertThat(validator.validate(jwt("semanticbase-api")).hasErrors()).isFalse();
        assertThat(validator.validate(jwt(List.of("another-api", "semanticbase-api"))).hasErrors()).isFalse();
    }

    @Test
    void rejectsMissingOrDifferentAudience() {
        assertThat(validator.validate(jwt("another-api")).hasErrors()).isTrue();
        assertThat(validator.validate(jwt(List.of())).hasErrors()).isTrue();
    }

    private Jwt jwt(Object audience) {
        return Jwt.withTokenValue("token")
                .header("alg", "RS256")
                .claim("aud", audience)
                .claim("sub", "subject")
                .issuedAt(Instant.now().minusSeconds(5))
                .expiresAt(Instant.now().plusSeconds(60))
                .build();
    }
}
