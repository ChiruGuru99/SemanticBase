package com.semanticbase.ingestion.pipeline;

import com.semanticbase.ingestion.domain.Document;
import com.semanticbase.ingestion.domain.IngestionStatus;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class DocumentRepository {

    private static final String SELECT_DOCUMENT = """
            SELECT id, tenant_id, source_name, content_type, byte_size,
                   checksum_sha256, status, attempt_count, last_error,
                   next_attempt_at, created_at, updated_at, completed_at
            FROM documents
            """;

    private final JdbcClient jdbc;
    private final IngestionProperties ingestionProperties;

    public DocumentRepository(JdbcClient jdbc, IngestionProperties ingestionProperties) {
        this.jdbc = jdbc;
        this.ingestionProperties = ingestionProperties;
    }

    public Optional<Document> findByTenantAndChecksum(String tenantId, String checksum) {
        try {
            Document document = jdbc.sql(SELECT_DOCUMENT + """
                            WHERE tenant_id = :tenant AND checksum_sha256 = :checksum
                            """)
                    .param("tenant", tenantId)
                    .param("checksum", checksum)
                    .query(this::mapDocument)
                    .single();
            return Optional.of(document);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    @Transactional
    public Submission insertPending(String tenantId, String sourceName, String contentType,
                                    long byteSize, String checksum, byte[] bytes) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:tenant, 0))")
                .param("tenant", tenantId)
                .query((rs, rowNum) -> 1)
                .list();

        Optional<Document> duplicate = findByTenantAndChecksum(tenantId, checksum);
        if (duplicate.isPresent()) {
            return new Submission(duplicate.orElseThrow(), true);
        }

        long stagedBytes = jdbc.sql("""
                        SELECT COALESCE(SUM(octet_length(j.staged_bytes)), 0)
                        FROM ingestion_jobs j
                        JOIN documents d ON d.id = j.document_id
                        WHERE d.tenant_id = :tenant
                          AND j.staged_bytes IS NOT NULL
                        """)
                .param("tenant", tenantId)
                .query(Long.class)
                .single();
        if (stagedBytes + byteSize > ingestionProperties.getMaxStagedBytesPerTenant()) {
            throw new StagedCapacityExceededException(
                    tenantId, ingestionProperties.getMaxStagedBytesPerTenant());
        }

        UUID id = UUID.randomUUID();
        Instant now = Instant.now();
        Optional<Document> created = jdbc.sql("""
                        INSERT INTO documents (id, tenant_id, source_name, content_type,
                                               byte_size, checksum_sha256, status, created_at, updated_at)
                        VALUES (:id, :tenant, :name, :ct, :size, :checksum, :status, :now, :now)
                        ON CONFLICT (tenant_id, checksum_sha256) DO NOTHING
                        RETURNING id, tenant_id, source_name, content_type, byte_size,
                                  checksum_sha256, status, attempt_count, last_error,
                                  next_attempt_at, created_at, updated_at, completed_at
                        """)
                .param("id", id)
                .param("tenant", tenantId)
                .param("name", sourceName)
                .param("ct", contentType)
                .param("size", byteSize)
                .param("checksum", checksum)
                .param("status", IngestionStatus.PENDING.name())
                .param("now", Timestamp.from(now))
                .query(this::mapDocument)
                .optional();
        if (created.isPresent()) {
            jdbc.sql("""
                            INSERT INTO ingestion_jobs
                                (document_id, state, staged_bytes, next_attempt_at, created_at, updated_at)
                            VALUES (:documentId, 'PENDING', :bytes, :now, :now, :now)
                            """)
                    .param("documentId", id)
                    .param("bytes", bytes)
                    .param("now", Timestamp.from(now))
                    .update();
            return new Submission(created.orElseThrow(), false);
        }

        Document existing = findByTenantAndChecksum(tenantId, checksum).orElseThrow(
                () -> new IllegalStateException("Duplicate document row disappeared during submission"));
        return new Submission(existing, true);
    }

    public java.util.List<Document> findRecent(String tenantId, int limit) {
        return jdbc.sql(SELECT_DOCUMENT + """
                        WHERE tenant_id = :tenant
                        ORDER BY created_at DESC
                        LIMIT :limit
                        """)
                .param("tenant", tenantId)
                .param("limit", limit)
                .query(this::mapDocument)
                .list();
    }

    public Optional<Document> findByTenantAndId(String tenantId, UUID id) {
        try {
            Document document = jdbc.sql(SELECT_DOCUMENT + """
                            WHERE tenant_id = :tenant AND id = :id
                            """)
                    .param("tenant", tenantId)
                    .param("id", id)
                    .query(this::mapDocument)
                    .single();
            return Optional.of(document);
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }

    private Document mapDocument(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Document(
                (UUID) rs.getObject("id"),
                rs.getString("tenant_id"),
                rs.getString("source_name"),
                rs.getString("content_type"),
                rs.getLong("byte_size"),
                rs.getString("checksum_sha256"),
                IngestionStatus.valueOf(rs.getString("status")),
                rs.getInt("attempt_count"),
                rs.getString("last_error"),
                toInstant(rs, "next_attempt_at"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                toInstant(rs, "completed_at")
        );
    }

    private Instant toInstant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        Timestamp timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    public record Submission(Document document, boolean duplicate) {}
}
