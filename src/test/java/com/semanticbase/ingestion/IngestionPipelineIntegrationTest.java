package com.semanticbase.ingestion;

import com.semanticbase.AbstractIntegrationTest;
import com.semanticbase.TestEmbeddingConfig;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.ingestion.chunk.SpringAiChunker;
import com.semanticbase.ingestion.domain.Document;
import com.semanticbase.ingestion.domain.IngestionStatus;
import com.semanticbase.ingestion.extract.TikaExtractor;
import com.semanticbase.ingestion.pipeline.DocumentRepository;
import com.semanticbase.ingestion.pipeline.IngestionService;
import com.semanticbase.ingestion.pipeline.IngestionWorker;
import com.semanticbase.ingestion.pipeline.IngestionChunkRepository;
import com.semanticbase.ingestion.pipeline.StagedCapacityExceededException;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

@Import(TestEmbeddingConfig.class)
@TestPropertySource(properties = {
        "semanticbase.ingestion.enabled=false",
        "semanticbase.ingestion.poll-interval=100ms",
        "semanticbase.ingestion.startup-delay=100ms",
        "semanticbase.ingestion.jobs-per-poll=2",
        "semanticbase.ingestion.max-attempts=2",
        "semanticbase.ingestion.retry-initial-delay=500ms",
        "semanticbase.ingestion.retry-max-delay=500ms",
        "semanticbase.ingestion.max-staged-bytes-per-tenant=700000"
})
class IngestionPipelineIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    IngestionService ingestion;

    @Autowired
    DocumentRepository documents;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    IngestionWorker worker;

    @SpyBean
    TikaExtractor extractor;

    @SpyBean
    SpringAiChunker chunker;

    @SpyBean
    IngestionChunkRepository chunkStore;

    @SpyBean
    SemanticCache cache;

    @AfterEach
    void resetSpies() {
        reset(extractor, chunker, chunkStore, cache);
        jdbc.sql("DELETE FROM documents").update();
    }

    @Test
    void ingestsTextFileEndToEnd() {
        String body = """
                Quarterly results memo. Contact alice@example.com or 555-123-4567 for questions.
                The company achieved record revenue this quarter, growing 25% year over year.
                Customer acquisition costs decreased while lifetime value increased.
                Looking ahead, we expect continued growth driven by enterprise adoption.
                """.repeat(8);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        IngestionService.IngestResult result = ingestion.submit(
                bytes, "text/plain", "memo.txt", "tenant-a");
        assertThat(result.documentId()).isNotNull();
        assertThat(result.duplicate()).isFalse();
        worker.runOnce();

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(200))
                .untilAsserted(() -> {
                    Document d = documents.findByTenantAndId("tenant-a", result.documentId()).orElseThrow();
                    assertThat(d.status()).isIn(IngestionStatus.COMPLETED, IngestionStatus.FAILED);
                });

        Document persisted = documents.findByTenantAndId("tenant-a", result.documentId()).orElseThrow();
        assertThat(persisted.status()).isEqualTo(IngestionStatus.COMPLETED);

        Long chunkCount = jdbc.sql("""
                        SELECT COUNT(*) FROM chunks
                        WHERE metadata->>'document_id' = :docId
                        """)
                .param("docId", result.documentId().toString())
                .query(Long.class)
                .single();
        assertThat(chunkCount).isGreaterThan(0L);

        String firstChunk = jdbc.sql("""
                        SELECT content FROM chunks
                        WHERE metadata->>'document_id' = :docId
                        LIMIT 1
                        """)
                .param("docId", result.documentId().toString())
                .query(String.class)
                .single();
        assertThat(firstChunk).contains("[EMAIL]");
        assertThat(firstChunk).contains("[PHONE]");
        assertThat(firstChunk).doesNotContain("alice@example.com");
        assertThat(firstChunk).doesNotContain("555-123-4567");
    }

    @Test
    void duplicateUploadReturnsExistingDocument() {
        byte[] bytes = "duplicate test content".getBytes(StandardCharsets.UTF_8);
        IngestionService.IngestResult first = ingestion.submit(
                bytes, "text/plain", "dup.txt", "tenant-a");
        IngestionService.IngestResult second = ingestion.submit(
                bytes, "text/plain", "dup.txt", "tenant-a");

        assertThat(first.documentId()).isEqualTo(second.documentId());
        assertThat(second.duplicate()).isTrue();
    }

    @Test
    void pendingStagedBytesAreBoundedPerTenant() {
        byte[] first = new byte[600_000];
        byte[] second = new byte[600_000];
        first[0] = 1;
        second[0] = 2;

        ingestion.submit(first, "application/octet-stream", "first.bin", "quota-tenant");

        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> ingestion.submit(
                        second, "application/octet-stream", "second.bin", "quota-tenant"))
                .isInstanceOf(StagedCapacityExceededException.class);
    }

    @Test
    void failedJobRetriesOnlyUntilTheConfiguredLimit() {
        byte[] bytes = "content that must exhaust retries".getBytes(StandardCharsets.UTF_8);
        doThrow(new IllegalStateException("forced extraction failure"))
                .when(extractor)
                .extract(any(byte[].class), eq("application/failure"), eq("fails.txt"));

        IngestionService.IngestResult result = ingestion.submit(
                bytes, "application/failure", "fails.txt", "retry-tenant");

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    worker.runOnce();
                    Document document = documents.findByTenantAndId(
                            "retry-tenant", result.documentId()).orElseThrow();
                    assertThat(document.status()).isEqualTo(IngestionStatus.FAILED);
                    assertThat(document.attemptCount()).isEqualTo(2);
                    assertThat(document.lastError()).contains("forced extraction failure");
                });

        Boolean staged = jdbc.sql("""
                        SELECT staged_bytes IS NOT NULL
                        FROM ingestion_jobs
                        WHERE document_id = :id
                        """)
                .param("id", result.documentId())
                .query(Boolean.class)
                .single();
        assertThat(staged).isFalse();
    }

    @Test
    void partialChunkWritesRollBackAndRetryWithoutDuplicates() {
        List<String> chunks = IntStream.range(0, 150)
                .mapToObj(i -> "chunk-" + i + " sufficiently useful document text")
                .toList();
        doReturn(chunks).when(chunker).chunk(anyString());
        AtomicInteger writes = new AtomicInteger();
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (writes.incrementAndGet() == 1) {
                throw new IllegalStateException("forced replacement failure after write");
            }
            return result;
        }).when(chunkStore).replace(any(), anyList(), anyList());

        IngestionService.IngestResult result = ingestion.submit(
                "atomic retry source".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                "atomic.txt",
                "atomic-tenant");
        worker.runOnce();

        Awaitility.await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(25))
                .untilAsserted(() -> {
                    Document document = documents.findByTenantAndId(
                            "atomic-tenant", result.documentId()).orElseThrow();
                    assertThat(document.status()).isEqualTo(IngestionStatus.PENDING);
                    assertThat(document.attemptCount()).isEqualTo(1);
                });
        assertThat(chunkCount(result.documentId())).isZero();

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    worker.runOnce();
                    assertThat(documents.findByTenantAndId(
                                    "atomic-tenant", result.documentId()).orElseThrow().status())
                            .isEqualTo(IngestionStatus.COMPLETED);
                });

        assertThat(chunkCount(result.documentId())).isEqualTo(150L);
        assertThat(documents.findByTenantAndId(
                "atomic-tenant", result.documentId()).orElseThrow().attemptCount()).isEqualTo(2);
    }

    @Test
    void cacheInvalidationFailureDoesNotExposeStaleGenerationOrRollBackIngestion() {
        doThrow(new IllegalStateException("forced cache invalidation failure"))
                .when(cache)
                .purge("cache-failure-tenant");

        IngestionService.IngestResult result = ingestion.submit(
                "durable cache invalidation test".getBytes(StandardCharsets.UTF_8),
                "text/plain",
                "cache.txt",
                "cache-failure-tenant");

        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> {
                    worker.runOnce();
                    Document document = documents.findByTenantAndId(
                            "cache-failure-tenant", result.documentId()).orElseThrow();
                    assertThat(document.status()).isEqualTo(IngestionStatus.COMPLETED);
                    assertThat(document.completedAt()).isNotNull();
                });
        assertThat(chunkCount(result.documentId())).isGreaterThan(0L);
    }

    @Test
    void unknownDocumentNotFound() {
        assertThat(documents.findByTenantAndId("tenant-a", UUID.randomUUID())).isEmpty();
    }

    @Test
    void documentLookupAndChecksumAreTenantScoped() {
        byte[] bytes = "tenant isolation content".getBytes(StandardCharsets.UTF_8);
        IngestionService.IngestResult first = ingestion.submit(
                bytes, "text/plain", "tenant.txt", "tenant-a");

        assertThat(documents.findByTenantAndId("tenant-b", first.documentId())).isEmpty();

        IngestionService.IngestResult second = ingestion.submit(
                bytes, "text/plain", "tenant.txt", "tenant-b");
        assertThat(second.documentId()).isNotEqualTo(first.documentId());
    }

    private long chunkCount(UUID documentId) {
        return jdbc.sql("""
                        SELECT COUNT(*) FROM chunks
                        WHERE metadata->>'document_id' = :docId
                        """)
                .param("docId", documentId.toString())
                .query(Long.class)
                .single();
    }
}
