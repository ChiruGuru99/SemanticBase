package com.semanticbase.ingestion.pipeline;

import com.semanticbase.cache.SemanticCache;
import com.semanticbase.ingestion.chunk.SpringAiChunker;
import com.semanticbase.ingestion.domain.Document;
import com.semanticbase.ingestion.domain.IngestionStatus;
import com.semanticbase.ingestion.extract.ExtractedDocument;
import com.semanticbase.ingestion.extract.TikaExtractor;
import com.semanticbase.ingestion.pii.PiiRedactor;
import com.semanticbase.provider.ProviderResilience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private static final String DEFAULT_TENANT = "default";
    private static final int VECTOR_BATCH_SIZE = 100;

    private final TikaExtractor extractor;
    private final PiiRedactor redactor;
    private final SpringAiChunker chunker;
    private final VectorStore vectorStore;
    private final DocumentRepository documents;
    private final SemanticCache cache;
    private final ProviderResilience providers;
    // Calls through the proxy so @Async applies; a plain this.processAsync() runs on the request thread.
    private final IngestionService self;

    public IngestionService(TikaExtractor extractor,
                            PiiRedactor redactor,
                            SpringAiChunker chunker,
                            VectorStore vectorStore,
                            DocumentRepository documents,
                            SemanticCache cache,
                            ProviderResilience providers,
                            @Lazy IngestionService self) {
        this.extractor = extractor;
        this.redactor = redactor;
        this.chunker = chunker;
        this.vectorStore = vectorStore;
        this.documents = documents;
        this.cache = cache;
        this.providers = providers;
        this.self = self;
    }

    public IngestResult submit(byte[] bytes, String contentType, String sourceName) {
        return submit(bytes, contentType, sourceName, DEFAULT_TENANT);
    }

    public IngestResult submit(byte[] bytes, String contentType, String sourceName, String tenantId) {
        String checksum = sha256(bytes);
        return documents.findByTenantAndChecksum(tenantId, checksum)
                .map(existing -> new IngestResult(existing.id(), existing.status(), true))
                .orElseGet(() -> {
                    Document created = documents.insertPending(tenantId, sourceName, contentType,
                            bytes.length, checksum);
                    try {
                        self.processAsync(created.id(), bytes, contentType, sourceName, tenantId);
                    } catch (RuntimeException e) {
                        documents.updateStatus(created.id(), IngestionStatus.FAILED);
                        throw e;
                    }
                    return new IngestResult(created.id(), IngestionStatus.PENDING, false);
                });
    }

    public IngestResult submit(Path path, String contentType, String sourceName, String tenantId)
            throws IOException {
        String checksum = sha256(path);
        long byteSize = Files.size(path);
        return documents.findByTenantAndChecksum(tenantId, checksum)
                .map(existing -> new IngestResult(existing.id(), existing.status(), true))
                .orElseGet(() -> {
                    Document created = documents.insertPending(tenantId, sourceName, contentType,
                            byteSize, checksum);
                    try {
                        self.processAsync(created.id(), path, contentType, sourceName, tenantId);
                    } catch (RuntimeException e) {
                        documents.updateStatus(created.id(), IngestionStatus.FAILED);
                        throw e;
                    }
                    return new IngestResult(created.id(), IngestionStatus.PENDING, false);
                });
    }

    @Async("ingestionExecutor")
    public void processAsync(UUID documentId, byte[] bytes, String contentType,
                             String sourceName, String tenantId) {
        try {
            documents.updateStatus(documentId, IngestionStatus.PROCESSING);
            ExtractedDocument extracted = extractor.extract(bytes, contentType, sourceName);
            processExtracted(documentId, extracted, tenantId);
        } catch (Exception e) {
            log.error("Ingestion failed for document {}", documentId, e);
            documents.updateStatus(documentId, IngestionStatus.FAILED);
        }
    }

    @Async("ingestionExecutor")
    public void processAsync(UUID documentId, Path path, String contentType,
                             String sourceName, String tenantId) {
        try {
            documents.updateStatus(documentId, IngestionStatus.PROCESSING);
            ExtractedDocument extracted = extractor.extract(path, contentType, sourceName);
            processExtracted(documentId, extracted, tenantId);
        } catch (Exception e) {
            log.error("Ingestion failed for document {}", documentId, e);
            documents.updateStatus(documentId, IngestionStatus.FAILED);
        } finally {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                log.warn("Could not delete temporary upload {}", path, e);
            }
        }
    }

    private void processExtracted(UUID documentId, ExtractedDocument extracted, String tenantId) {
        String redacted = redactor.redact(extracted.text());
        List<String> chunks = chunker.chunk(redacted);

        if (chunks.isEmpty()) {
            log.warn("Document {} produced no chunks (empty or unreadable content)", documentId);
            documents.updateStatus(documentId, IngestionStatus.FAILED);
            return;
        }

        storeChunks(documentId, tenantId, extracted.sourceName(), chunks);
        documents.updateStatus(documentId, IngestionStatus.COMPLETED);
        cache.purge(tenantId);
        log.info("Ingested document {} ({} chunks)", documentId, chunks.size());
    }

    private void storeChunks(UUID documentId, String tenantId, String sourceName, List<String> chunks) {
        for (int offset = 0; offset < chunks.size(); offset += VECTOR_BATCH_SIZE) {
            int end = Math.min(offset + VECTOR_BATCH_SIZE, chunks.size());
            List<org.springframework.ai.document.Document> batch =
                    new java.util.ArrayList<>(end - offset);
            for (int i = offset; i < end; i++) {
                Map<String, Object> metadata = Map.of(
                        "document_id", documentId.toString(),
                        "tenant_id", tenantId,
                        "chunk_index", i,
                        "source_name", sourceName
                );
                batch.add(new org.springframework.ai.document.Document(chunks.get(i), metadata));
            }
            providers.embeddingWrite("embedding.ingest", () -> {
                vectorStore.add(batch);
                return null;
            });
        }
    }

    private String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private String sha256(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                md.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record IngestResult(UUID documentId, IngestionStatus status, boolean duplicate) {}
}
