package com.semanticbase.ingestion;

import com.semanticbase.AbstractIntegrationTest;
import com.semanticbase.TestEmbeddingConfig;
import com.semanticbase.ingestion.domain.Document;
import com.semanticbase.ingestion.domain.IngestionStatus;
import com.semanticbase.ingestion.pipeline.DocumentRepository;
import com.semanticbase.ingestion.pipeline.IngestionJobRepository;
import com.semanticbase.ingestion.pipeline.IngestionProcessor;
import com.semanticbase.ingestion.pipeline.IngestionService;
import com.semanticbase.ingestion.pipeline.IngestionWorker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestEmbeddingConfig.class)
@TestPropertySource(properties = {
        "semanticbase.ingestion.enabled=false",
        "semanticbase.ingestion.poll-interval=100ms",
        "semanticbase.ingestion.startup-delay=100ms",
        "semanticbase.ingestion.jobs-per-poll=2",
        "semanticbase.ingestion.max-attempts=2",
        "semanticbase.ingestion.retry-initial-delay=500ms",
        "semanticbase.ingestion.retry-max-delay=500ms"
})
class DurableIngestionRecoveryIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    IngestionService ingestion;

    @Autowired
    IngestionJobRepository jobs;

    @Autowired
    IngestionProcessor processor;

    @Autowired
    IngestionWorker worker;

    @Autowired
    DocumentRepository documents;

    @Autowired
    JdbcClient jdbc;

    @AfterEach
    void cleanDocuments() {
        jdbc.sql("DELETE FROM documents").update();
    }

    @Test
    void stagedBytesSurviveRestartAndExpiredLeaseIsRecovered() {
        byte[] bytes = "recover this upload after a worker restart".getBytes(StandardCharsets.UTF_8);
        IngestionService.IngestResult result = ingestion.submit(
                bytes, "text/plain", "restart.txt", "restart-tenant");

        IngestionJobRepository.ClaimedJob abandoned = jobs.claimNext(
                UUID.randomUUID(), Instant.now().plusSeconds(60), 2).orElseThrow();
        assertThat(abandoned.bytes()).isEqualTo(bytes);
        assertThat(abandoned.attempt()).isEqualTo(1);

        jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET lease_expires_at = now() - interval '1 second'
                        WHERE document_id = :id
                        """)
                .param("id", result.documentId())
                .update();

        worker.recoverOnStartup();

        Document recovered = documents.findByTenantAndId(
                "restart-tenant", result.documentId()).orElseThrow();
        assertThat(recovered.status()).isEqualTo(IngestionStatus.PENDING);
        String jobState = jdbc.sql("""
                        SELECT state FROM ingestion_jobs WHERE document_id = :id
                        """)
                .param("id", result.documentId())
                .query(String.class)
                .single();
        assertThat(jobState).isEqualTo("PENDING");

        IngestionJobRepository.ClaimedJob reclaimed = jobs.claimNext(
                UUID.randomUUID(), Instant.now().plusSeconds(60), 2).orElseThrow();
        assertThat(reclaimed.documentId()).isEqualTo(result.documentId());
        assertThat(reclaimed.attempt()).isEqualTo(2);
        assertThat(reclaimed.bytes()).isEqualTo(bytes);
        processor.process(reclaimed);

        assertThat(documents.findByTenantAndId(
                        "restart-tenant", result.documentId()).orElseThrow().status())
                .isEqualTo(IngestionStatus.COMPLETED);
    }

    @Test
    void concurrentWorkersCannotClaimTheSameJob() throws Exception {
        IngestionService.IngestResult result = ingestion.submit(
                "only one worker may process this".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                "claim.txt",
                "claim-tenant");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Optional<IngestionJobRepository.ClaimedJob>>> futures =
                    List.of(
                            executor.submit(() -> claimAfterGate(ready, start)),
                            executor.submit(() -> claimAfterGate(ready, start)));
            ready.await();
            start.countDown();

            List<IngestionJobRepository.ClaimedJob> claims = futures.stream()
                    .map(future -> {
                        try {
                            return future.get();
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .flatMap(Optional::stream)
                    .toList();
            assertThat(claims).hasSize(1);
            assertThat(claims.get(0).documentId()).isEqualTo(result.documentId());
            processor.process(claims.get(0));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void repeatedlyExpiredLeasesBecomeTerminalAtTheAttemptLimit() {
        IngestionService.IngestResult result = ingestion.submit(
                "abandoned by crashed workers".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                "crash.txt",
                "crash-tenant");

        IngestionJobRepository.ClaimedJob first = jobs.claimNext(
                UUID.randomUUID(), Instant.now().plusSeconds(30), 2).orElseThrow();
        expireLease(result.documentId());
        IngestionJobRepository.RecoveryResult firstRecovery = jobs.recoverExpiredLeases(2);
        assertThat(firstRecovery.recovered()).isEqualTo(1);
        assertThat(firstRecovery.failed()).isZero();

        IngestionJobRepository.ClaimedJob second = jobs.claimNext(
                UUID.randomUUID(), Instant.now().plusSeconds(30), 2).orElseThrow();
        assertThat(second.attempt()).isEqualTo(2);
        expireLease(result.documentId());
        IngestionJobRepository.RecoveryResult finalRecovery = jobs.recoverExpiredLeases(2);

        assertThat(finalRecovery.recovered()).isZero();
        assertThat(finalRecovery.failed()).isEqualTo(1);
        Document terminal = documents.findByTenantAndId(
                "crash-tenant", result.documentId()).orElseThrow();
        assertThat(terminal.status()).isEqualTo(IngestionStatus.FAILED);
        assertThat(terminal.attemptCount()).isEqualTo(2);
        assertThat(terminal.lastError()).contains("maximum of 2 attempts");
        assertThat(jobs.claimNext(
                UUID.randomUUID(), Instant.now().plusSeconds(30), 2)).isEmpty();
        assertThat(first.documentId()).isEqualTo(result.documentId());
    }

    @Test
    void duplicateSubmissionIsTenantScopedAndDoesNotDuplicateStagedBytes() {
        byte[] bytes = "tenant scoped duplicate".getBytes(StandardCharsets.UTF_8);
        IngestionService.IngestResult first = ingestion.submit(
                bytes, "text/plain", "same.txt", "tenant-a");
        IngestionService.IngestResult duplicate = ingestion.submit(
                bytes, "text/plain", "renamed.txt", "tenant-a");
        IngestionService.IngestResult otherTenant = ingestion.submit(
                bytes, "text/plain", "same.txt", "tenant-b");

        assertThat(duplicate.documentId()).isEqualTo(first.documentId());
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(otherTenant.documentId()).isNotEqualTo(first.documentId());
        assertThat(otherTenant.duplicate()).isFalse();

        Long stagedJobs = jdbc.sql("""
                        SELECT COUNT(*) FROM ingestion_jobs
                        WHERE document_id IN (:first, :other)
                        """)
                .param("first", first.documentId())
                .param("other", otherTenant.documentId())
                .query(Long.class)
                .single();
        assertThat(stagedJobs).isEqualTo(2L);
    }

    private Optional<IngestionJobRepository.ClaimedJob> claimAfterGate(
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        start.await();
        return jobs.claimNext(UUID.randomUUID(), Instant.now().plusSeconds(30), 2);
    }

    private void expireLease(UUID documentId) {
        jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET lease_expires_at = now() - interval '1 second'
                        WHERE document_id = :id
                        """)
                .param("id", documentId)
                .update();
    }
}
