package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimiterTest {

    @Test
    void enforcesTenantAndUserBucketsIndependently() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getRateLimit().setTenantChatRequestsPerMinute(2);
        properties.getRateLimit().setUserChatRequestsPerMinute(1);
        RateLimiter limiter = new RateLimiter(properties, new SimpleMeterRegistry());

        limiter.checkChat("tenant-a", "user-a");
        limiter.checkChat("tenant-a", "user-b");
        assertThatThrownBy(() -> limiter.checkChat("tenant-a", "user-c"))
                .isInstanceOf(RateLimitExceededException.class)
                .hasMessageContaining("rate limit")
                .extracting(error -> ((RateLimitExceededException) error).retryAfterSeconds())
                .isEqualTo(60L);

        assertThatThrownBy(() -> limiter.checkChat("tenant-b", "user-a"))
                .isInstanceOf(RateLimitExceededException.class);
        limiter.checkChat("tenant-b", "user-c");
    }

    @Test
    void canDisableLimitsForControlledLocalUse() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getRateLimit().setEnabled(false);
        properties.getRateLimit().setUserIngestRequestsPerMinute(0);
        RateLimiter limiter = new RateLimiter(properties, new SimpleMeterRegistry());

        for (int i = 0; i < 20; i++) limiter.checkIngest("tenant", "user");
    }
}
