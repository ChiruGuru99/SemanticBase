package com.semanticbase.ingestion.pipeline;

import com.semanticbase.ingestion.domain.Document;
import com.semanticbase.ingestion.domain.IngestionStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

@Service
public class IngestionService {

    private static final String DEFAULT_TENANT = "default";

    private final DocumentRepository documents;
    private final IngestionMetrics metrics;

    public IngestionService(DocumentRepository documents, IngestionMetrics metrics) {
        this.documents = documents;
        this.metrics = metrics;
    }

    public IngestResult submit(byte[] bytes, String contentType, String sourceName) {
        return submit(bytes, contentType, sourceName, DEFAULT_TENANT);
    }

    public IngestResult submit(byte[] bytes, String contentType, String sourceName, String tenantId) {
        DocumentRepository.Submission submission = documents.insertPending(
                tenantId, sourceName, contentType, bytes.length, sha256(bytes), bytes);
        Document document = submission.document();
        metrics.submitted(submission.duplicate());
        return new IngestResult(document.id(), document.status(), submission.duplicate());
    }

    public IngestResult submit(Path path, String contentType, String sourceName, String tenantId)
            throws IOException {
        return submit(Files.readAllBytes(path), contentType, sourceName, tenantId);
    }

    private String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public record IngestResult(UUID documentId, IngestionStatus status, boolean duplicate) {}
}
