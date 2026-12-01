package com.semanticbase.protection;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RateLimiter {
    private static final long WINDOW_MILLIS = 60_000;
    private static final RedisScript<Long> INCREMENT = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);
    private final ProtectionProperties properties;
    private final MeterRegistry metrics;
    private final StringRedisTemplate redis;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimiter(ProtectionProperties properties, MeterRegistry metrics) {
        this(properties, metrics, null);
    }

    @Autowired
    public RateLimiter(ProtectionProperties properties,
                       MeterRegistry metrics,
                       StringRedisTemplate redis) {
        this.properties = properties;
        this.metrics = metrics;
        this.redis = redis;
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
        long count = redis == null
                ? incrementLocal(operation, scope, identity)
                : incrementDistributed(operation, scope, identity);
        if (count > maximum) reject(operation, scope);
        metrics.counter("semanticbase.rate_limit.requests", "operation", operation,
                "scope", scope, "outcome", "allowed").increment();
    }

    private long incrementLocal(String operation, String scope, String identity) {
        String key = operation + ":" + scope + ":" + identity;
        long now = System.currentTimeMillis();
        Window window = windows.compute(key, (ignored, current) -> {
            if (current == null || now - current.started >= WINDOW_MILLIS) {
                return new Window(now, 1);
            }
            current.count++;
            return current;
        });
        if (windows.size() > 10_000) windows.entrySet().removeIf(
                entry -> now - entry.getValue().started > 2 * WINDOW_MILLIS);
        return window.count;
    }

    private long incrementDistributed(String operation, String scope, String identity) {
        try {
            Long count = redis.execute(
                    INCREMENT,
                    List.of("sb:rate-limit:" + operation + ":" + scope + ":" + sha256(identity)),
                    Long.toString(WINDOW_MILLIS / 1_000));
            if (count == null) {
                throw new IllegalStateException("Redis rate-limit increment returned no count");
            }
            return count;
        } catch (RuntimeException error) {
            metrics.counter("semanticbase.rate_limit.errors",
                    "operation", operation, "scope", scope).increment();
            throw new RateLimitUnavailableException();
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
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
