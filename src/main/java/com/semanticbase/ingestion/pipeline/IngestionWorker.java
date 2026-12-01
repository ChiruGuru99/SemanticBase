package com.semanticbase.ingestion.pipeline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class IngestionWorker {

    private static final Logger log = LoggerFactory.getLogger(IngestionWorker.class);

    private final IngestionProperties properties;
    private final IngestionJobRepository jobs;
    private final IngestionProcessor processor;
    private final IngestionMetrics metrics;
    private final UUID workerId = UUID.randomUUID();
    private final AtomicBoolean polling = new AtomicBoolean();

    public IngestionWorker(IngestionProperties properties,
                           IngestionJobRepository jobs,
                           IngestionProcessor processor,
                           IngestionMetrics metrics) {
        this.properties = properties;
        this.jobs = jobs;
        this.processor = processor;
        this.metrics = metrics;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        IngestionJobRepository.RecoveryResult recovery =
                jobs.recoverExpiredLeases(properties.getMaxAttempts());
        metrics.leasesRecovered(recovery.recovered());
        metrics.expiredLeasesFailed(recovery.failed());
        metrics.queueDepth(jobs.queueDepth());
        log.info("Recovered {} expired ingestion leases on startup; {} exhausted",
                recovery.recovered(), recovery.failed());
        poll();
    }

    @Scheduled(
            fixedDelayString = "${semanticbase.ingestion.poll-interval:1s}",
            initialDelayString = "${semanticbase.ingestion.startup-delay:0s}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }
        runOnce();
    }

    public void runOnce() {
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        try {
            IngestionJobRepository.RecoveryResult recovery =
                    jobs.recoverExpiredLeases(properties.getMaxAttempts());
            metrics.leasesRecovered(recovery.recovered());
            metrics.expiredLeasesFailed(recovery.failed());
            metrics.queueDepth(jobs.queueDepth());
            for (int processed = 0; processed < properties.getJobsPerPoll(); processed++) {
                var claim = jobs.claimNext(
                        workerId,
                        Instant.now().plus(properties.getLeaseDuration()),
                        properties.getMaxAttempts());
                if (claim.isEmpty()) {
                    break;
                }
                process(claim.orElseThrow());
            }
            metrics.queueDepth(jobs.queueDepth());
        } catch (Exception e) {
            log.error("Ingestion worker poll failed", e);
        } finally {
            polling.set(false);
        }
    }

    @Scheduled(
            fixedDelayString = "${semanticbase.ingestion.cleanup-interval:1h}",
            initialDelayString = "${semanticbase.ingestion.cleanup-interval:1h}")
    public void cleanupStagedBytes() {
        if (!properties.isEnabled()) {
            return;
        }
        int retired = jobs.clearExpiredStagedBytes(
                Instant.now().minus(properties.getStagedBytesRetention()));
        metrics.bytesRetired(retired);
        if (retired > 0) {
            log.info("Cleared staged upload bytes for {} terminal ingestion jobs", retired);
        }
    }

    private void process(IngestionJobRepository.ClaimedJob claim) {
        Instant started = Instant.now();
        metrics.claimed(claim.recovered());
        try {
            processor.process(claim);
            metrics.completed(claim.attempt(), Duration.between(started, Instant.now()));
        } catch (Exception e) {
            Duration elapsed = Duration.between(started, Instant.now());
            boolean terminal = claim.attempt() >= properties.getMaxAttempts();
            Instant nextAttempt = Instant.now().plus(properties.retryDelay(claim.attempt()));
            String error = failureMessage(e);
            boolean recorded = jobs.recordFailure(claim, error, terminal, nextAttempt);
            if (recorded && terminal) {
                metrics.failed(claim.attempt(), elapsed);
                log.error("Ingestion failed permanently for document {} after {} attempts: {}",
                        claim.documentId(), claim.attempt(), error, e);
            } else if (recorded) {
                metrics.retryScheduled(claim.attempt(), elapsed);
                log.warn("Ingestion attempt {} failed for document {}; retrying at {}",
                        claim.attempt(), claim.documentId(), nextAttempt, e);
            } else {
                log.debug("Expired ingestion attempt ignored for document {}", claim.documentId());
            }
        }
    }

    private static String failureMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message == null || message.isBlank()
                ? root.getClass().getSimpleName()
                : root.getClass().getSimpleName() + ": " + message;
    }
}
