package com.semanticbase.provider;

import com.semanticbase.config.ProtectionProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Signal;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Component
public class ProviderResilience {
    private final Guard chat;
    private final Guard embedding;

    public ProviderResilience(ProtectionProperties properties, MeterRegistry metrics) {
        this.chat = new Guard("chat", properties.getProvider().getChat(), metrics);
        this.embedding = new Guard("embedding", properties.getProvider().getEmbedding(), metrics);
    }

    public <T> T embedding(String operation, Supplier<T> call) {
        return embedding.call(operation, call, true);
    }

    public <T> T embeddingWrite(String operation, Supplier<T> call) {
        return embedding.call(operation, call, false);
    }

    public <T> Flux<T> chat(String operation, Supplier<Flux<T>> call) {
        return chat.stream(operation, call);
    }

    @PreDestroy
    void close() {
        chat.close();
        embedding.close();
    }

    private static final class Guard {
        private final String dependency;
        private final ProtectionProperties.Dependency config;
        private final MeterRegistry metrics;
        private final Semaphore concurrency;
        private final CircuitBreaker circuit;
        private final ThreadPoolExecutor executor;

        private Guard(String dependency, ProtectionProperties.Dependency config, MeterRegistry metrics) {
            this.dependency = dependency;
            this.config = config;
            this.metrics = metrics;
            int maxConcurrent = Math.max(1, config.getMaxConcurrent());
            this.concurrency = new Semaphore(maxConcurrent);
            this.circuit = new CircuitBreaker(config.getCircuitFailureThreshold(), config.getCircuitOpen());
            AtomicInteger threadNumber = new AtomicInteger();
            ThreadFactory threads = task -> {
                Thread thread = new Thread(task, "provider-" + dependency + "-" + threadNumber.incrementAndGet());
                thread.setDaemon(true);
                return thread;
            };
            this.executor = new ThreadPoolExecutor(
                    maxConcurrent, maxConcurrent, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(Math.max(1, maxConcurrent * 2)), threads,
                    new ThreadPoolExecutor.AbortPolicy());
            metrics.gauge("semanticbase.provider.concurrency.available",
                    java.util.List.of(io.micrometer.core.instrument.Tag.of("dependency", dependency)),
                    concurrency, Semaphore::availablePermits);
            metrics.gauge("semanticbase.provider.circuit.state",
                    java.util.List.of(io.micrometer.core.instrument.Tag.of("dependency", dependency)),
                    circuit, breaker -> breaker.state().ordinal());
        }

        private <T> T call(String operation, Supplier<T> supplier, boolean retry) {
            acquire(operation);
            int attempts = retry ? Math.max(1, config.getMaxAttempts()) : 1;
            try {
                Throwable last = null;
                for (int attempt = 1; attempt <= attempts; attempt++) {
                    Future<T> future = null;
                    try {
                        future = executor.submit(supplier::get);
                        T result = future.get(config.getTimeout().toMillis(), TimeUnit.MILLISECONDS);
                        circuit.success();
                        outcome(operation, "success");
                        return result;
                    } catch (TimeoutException e) {
                        if (future != null) future.cancel(true);
                        last = new ProviderCallException(dependency, operation, e, true);
                        outcome(operation, "timeout");
                    } catch (ExecutionException e) {
                        last = e.getCause();
                        outcome(operation, "failure");
                    } catch (RejectedExecutionException e) {
                        last = e;
                        outcome(operation, "rejected");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        last = e;
                        break;
                    }
                    if (attempt < attempts && retryable(last)) {
                        retryMetric(operation);
                        sleepBackoff(attempt);
                    } else {
                        break;
                    }
                }
                circuit.failure();
                boolean timeout = last instanceof ProviderCallException p && p.timeout();
                if (last instanceof RejectedExecutionException) {
                    outcome(operation, "rejected");
                }
                throw new ProviderCallException(dependency, operation, last, timeout);
            } finally {
                concurrency.release();
            }
        }

        private <T> Flux<T> stream(String operation, Supplier<Flux<T>> supplier) {
            return Flux.defer(() -> {
                acquire(operation);
                AtomicBoolean emitted = new AtomicBoolean();
                return absoluteTimeout(Flux.defer(supplier), config.getTimeout())
                        .doOnNext(ignored -> emitted.set(true))
                        .retryWhen(Retry.backoff(Math.max(0, config.getMaxAttempts() - 1L),
                                        safeBackoff(config.getRetryBackoff()))
                                .filter(error -> !emitted.get() && retryable(error))
                                .doBeforeRetry(signal -> retryMetric(operation)))
                        .doOnComplete(() -> {
                            circuit.success();
                            outcome(operation, "success");
                        })
                        .doOnError(error -> {
                            circuit.failure();
                            boolean timeout = error instanceof TimeoutException;
                            outcome(operation, timeout ? "timeout" : "failure");
                        })
                        .onErrorMap(error -> new ProviderCallException(
                                dependency, operation, error, error instanceof TimeoutException))
                        .doFinally(signal -> concurrency.release());
            });
        }

        private void acquire(String operation) {
            if (!concurrency.tryAcquire()) {
                outcome(operation, "rejected");
                throw new ProviderCallException(dependency, operation, false);
            }
            if (!circuit.tryAcquire()) {
                concurrency.release();
                outcome(operation, "rejected");
                throw new ProviderCallException(dependency, operation, false);
            }
        }

        private void sleepBackoff(int attempt) {
            try {
                Thread.sleep(Math.min(
                        config.getRetryBackoff().multipliedBy(1L << Math.max(0, attempt - 1)).toMillis(),
                        5_000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static Duration safeBackoff(Duration backoff) {
            return backoff == null || backoff.isNegative() || backoff.isZero()
                    ? Duration.ofMillis(100) : backoff;
        }

        private static <T> Flux<T> absoluteTimeout(Flux<T> source, Duration timeout) {
            Flux<Signal<T>> sourceSignals = source.materialize();
            Flux<Signal<T>> deadline = reactor.core.publisher.Mono.delay(timeout)
                    .then(reactor.core.publisher.Mono.fromSupplier(
                            () -> Signal.<T>error(new TimeoutException("provider call timed out"))))
                    .flux();
            return Flux.merge(sourceSignals, deadline)
                    .takeUntil(signal -> signal.isOnComplete() || signal.isOnError())
                    .dematerialize();
        }

        private boolean retryable(Throwable error) {
            if (error == null) return false;
            if (error instanceof TimeoutException || error instanceof java.io.IOException
                    || error instanceof ProviderCallException provider && provider.timeout()) return true;
            Throwable cause = error;
            while (cause != null) {
                if (cause instanceof WebClientResponseException response) {
                    return response.getStatusCode().value() == 408
                            || response.getStatusCode().value() == 429
                            || response.getStatusCode().is5xxServerError();
                }
                if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException) {
                    return true;
                }
                cause = cause.getCause();
            }
            return true;
        }

        private void outcome(String operation, String result) {
            Counter.builder("semanticbase.provider.calls")
                    .tag("dependency", dependency)
                    .tag("operation", operation)
                    .tag("outcome", result)
                    .register(metrics)
                    .increment();
        }

        private void retryMetric(String operation) {
            Counter.builder("semanticbase.provider.retries")
                    .tag("dependency", dependency).tag("operation", operation)
                    .register(metrics).increment();
        }

        private void close() {
            executor.shutdownNow();
        }
    }
}
