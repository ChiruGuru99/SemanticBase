package com.semanticbase.ingestion.pipeline;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class IngestionMetrics {

    private final MeterRegistry registry;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong processing = new AtomicLong();

    public IngestionMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("semanticbase.ingestion.queue", pending, AtomicLong::get)
                .tag("state", "pending")
                .description("Durable ingestion jobs awaiting a claim")
                .register(registry);
        Gauge.builder("semanticbase.ingestion.queue", processing, AtomicLong::get)
                .tag("state", "processing")
                .description("Durable ingestion jobs with active leases")
                .register(registry);
    }

    public void submitted(boolean duplicate) {
        counter(duplicate ? "duplicate" : "submitted").increment();
    }

    public void claimed(boolean recovered) {
        counter(recovered ? "recovered" : "claimed").increment();
    }

    public void completed(int attempt, Duration elapsed) {
        counter("completed").increment();
        attempts(attempt);
        duration("completed").record(elapsed);
    }

    public void retryScheduled(int attempt, Duration elapsed) {
        counter("retried").increment();
        attempts(attempt);
        duration("retry").record(elapsed);
    }

    public void failed(int attempt, Duration elapsed) {
        counter("failed").increment();
        attempts(attempt);
        duration("failed").record(elapsed);
    }

    public void leasesRecovered(int count) {
        if (count > 0) {
            counter("recovered").increment(count);
        }
    }

    public void expiredLeasesFailed(int count) {
        if (count > 0) {
            counter("failed").increment(count);
        }
    }

    public void queueDepth(IngestionJobRepository.QueueDepth depth) {
        pending.set(depth.pending());
        processing.set(depth.processing());
    }

    public void bytesRetired(int count) {
        if (count > 0) {
            counter("staged_bytes_retired").increment(count);
        }
    }

    private Counter counter(String outcome) {
        return registry.counter("semanticbase.ingestion.jobs", "outcome", outcome);
    }

    private void attempts(int attempt) {
        DistributionSummary.builder("semanticbase.ingestion.attempts")
                .description("Attempt number when an ingestion job ends an execution")
                .register(registry)
                .record(attempt);
    }

    private Timer duration(String outcome) {
        return Timer.builder("semanticbase.ingestion.duration")
                .description("Time spent processing a claimed ingestion job")
                .tag("outcome", outcome)
                .register(registry);
    }
}
