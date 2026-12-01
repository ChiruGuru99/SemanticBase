package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RateLimiter {
    private static final long WINDOW_MILLIS = 60_000;
    private final ProtectionProperties properties;
    private final MeterRegistry metrics;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimiter(ProtectionProperties properties, MeterRegistry metrics) {
        this.properties = properties;
        this.metrics = metrics;
    }

    public void checkChat(String tenant, String user) {
        ProtectionProperties.RateLimit limit = properties.getRateLimit();
        check("chat", "tenant", tenant, limit.getTenantChatRequestsPerMinute());
        check("chat", "user", user, limit.getUserChatRequestsPerMinute());
    }

    public void checkIngest(String tenant, String user) {
        ProtectionProperties.RateLimit limit = properties.getRateLimit();
        check("ingest", "tenant", tenant, limit.getTenantIngestRequestsPerMinute());
        check("ingest", "user", user, limit.getUserIngestRequestsPerMinute());
    }

    private void check(String operation, String scope, String identity, int maximum) {
        if (!properties.getRateLimit().isEnabled()) return;
        if (maximum <= 0) {
            reject(operation, scope);
        }
        String key = operation + ":" + scope + ":" + identity;
        long now = System.currentTimeMillis();
        Window window = windows.compute(key, (ignored, current) -> {
            if (current == null || now - current.started >= WINDOW_MILLIS) {
                return new Window(now, 1);
            }
            current.count++;
            return current;
        });
        if (window.count > maximum) reject(operation, scope);
        metrics.counter("semanticbase.rate_limit.requests", "operation", operation,
                "scope", scope, "outcome", "allowed").increment();
        if (windows.size() > 10_000) windows.entrySet().removeIf(
                entry -> now - entry.getValue().started > 2 * WINDOW_MILLIS);
    }

    private void reject(String operation, String scope) {
        metrics.counter("semanticbase.rate_limit.requests", "operation", operation,
                "scope", scope, "outcome", "rejected").increment();
        throw new RateLimitExceededException(60);
    }

    private static final class Window {
        private final long started;
        private int count;
        private Window(long started, int count) {
            this.started = started;
            this.count = count;
        }
    }
}
