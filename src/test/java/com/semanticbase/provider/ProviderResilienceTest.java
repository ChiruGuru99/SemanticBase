package com.semanticbase.provider;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProviderResilienceTest {

    @Test
    void timesOutSlowEmbeddingCalls() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getProvider().getEmbedding().setTimeout(Duration.ofMillis(30));
        properties.getProvider().getEmbedding().setMaxAttempts(1);
        ProviderResilience resilience = new ProviderResilience(properties, new SimpleMeterRegistry());

        assertThatThrownBy(() -> resilience.embedding("test", () -> {
            sleep(200);
            return "late";
        }))
                .isInstanceOf(ProviderCallException.class)
                .extracting(error -> ((ProviderCallException) error).timeout())
                .isEqualTo(true);
        resilience.close();
    }

    @Test
    void retriesTransientEmbeddingFailures() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getProvider().getEmbedding().setMaxAttempts(2);
        properties.getProvider().getEmbedding().setRetryBackoff(Duration.ofMillis(1));
        ProviderResilience resilience = new ProviderResilience(properties, new SimpleMeterRegistry());
        AtomicInteger calls = new AtomicInteger();

        String result = resilience.embedding("test", () -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("transient");
            return "ok";
        });

        assertThat(result).isEqualTo("ok");
        assertThat(calls).hasValue(2);
        resilience.close();
    }

    @Test
    void doesNotRetryStreamingAfterContentHasBeenEmitted() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getProvider().getChat().setMaxAttempts(3);
        properties.getProvider().getChat().setRetryBackoff(Duration.ofMillis(1));
        ProviderResilience resilience = new ProviderResilience(properties, new SimpleMeterRegistry());
        AtomicInteger calls = new AtomicInteger();

        assertThatThrownBy(() -> resilience.chat("test", () -> {
            calls.incrementAndGet();
            return Flux.concat(Flux.just("partial"), Flux.error(new IllegalStateException("failed")));
        }).collectList().block())
                .isInstanceOf(ProviderCallException.class);
        assertThat(calls).hasValue(1);
        resilience.close();
    }

    @Test
    void circuitOpensAndRejectsUntilTheCooldown() {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getProvider().getEmbedding().setMaxAttempts(1);
        properties.getProvider().getEmbedding().setCircuitFailureThreshold(1);
        properties.getProvider().getEmbedding().setCircuitOpen(Duration.ofMinutes(1));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ProviderResilience resilience = new ProviderResilience(properties, registry);

        assertThatThrownBy(() -> resilience.embedding("test",
                () -> { throw new IllegalStateException("down"); }))
                .isInstanceOf(ProviderCallException.class);
        assertThatThrownBy(() -> resilience.embedding("test", () -> "must not run"))
                .isInstanceOf(ProviderCallException.class);

        assertThat(registry.get("semanticbase.provider.calls")
                .tags("dependency", "embedding", "operation", "test", "outcome", "rejected")
                .counter().count()).isEqualTo(1d);
        resilience.close();
    }

    @Test
    void boundsConcurrentProviderCalls() throws Exception {
        ProtectionProperties properties = new ProtectionProperties();
        properties.getProvider().getEmbedding().setMaxConcurrent(1);
        properties.getProvider().getEmbedding().setMaxAttempts(1);
        ProviderResilience resilience = new ProviderResilience(properties, new SimpleMeterRegistry());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread first = new Thread(() -> resilience.embedding("test", () -> {
            started.countDown();
            try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "done";
        }));
        first.start();
        started.await();

        assertThatThrownBy(() -> resilience.embedding("test", () -> "rejected"))
                .isInstanceOf(ProviderCallException.class);
        release.countDown();
        first.join();
        resilience.close();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }
}
