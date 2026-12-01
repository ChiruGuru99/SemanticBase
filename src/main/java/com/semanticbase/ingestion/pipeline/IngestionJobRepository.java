package com.semanticbase.ingestion.pipeline;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class IngestionJobRepository {

    private static final int MAX_ERROR_LENGTH = 8_000;

    private final JdbcClient jdbc;

    public IngestionJobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Optional<ClaimedJob> claimNext(UUID owner, Instant leaseExpiresAt, int maxAttempts) {
        Optional<JobCandidate> candidate = jdbc.sql("""
                        SELECT j.document_id, d.tenant_id, d.source_name, d.content_type,
                               j.staged_bytes, j.attempt_count, j.state
                        FROM ingestion_jobs j
                        JOIN documents d ON d.id = j.document_id
                        WHERE j.staged_bytes IS NOT NULL
                          AND ((j.state = 'PENDING' AND j.next_attempt_at <= now())
                               OR (j.state = 'PROCESSING' AND j.lease_expires_at <= now()))
                        ORDER BY j.next_attempt_at, j.created_at
                        FOR UPDATE OF j SKIP LOCKED
                        LIMIT 1
                        """)
                .query((rs, rowNum) -> new JobCandidate(
                        (UUID) rs.getObject("document_id"),
                        rs.getString("tenant_id"),
                        rs.getString("source_name"),
                        rs.getString("content_type"),
                        rs.getBytes("staged_bytes"),
                        rs.getInt("attempt_count"),
                        rs.getString("state")))
                .optional();

        if (candidate.isEmpty()) {
            return Optional.empty();
        }

        JobCandidate job = candidate.orElseThrow();
        if (job.attempt() >= maxAttempts) {
            failExhaustedLease(job, maxAttempts);
            return Optional.empty();
        }
        int attempt = job.attempt() + 1;
        Instant now = Instant.now();
        jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET state = 'PROCESSING',
                            attempt_count = :attempt,
                            lease_owner = :owner,
                            lease_expires_at = :leaseUntil,
                            started_at = COALESCE(started_at, :now),
                            updated_at = :now
                        WHERE document_id = :documentId
                        """)
                .param("attempt", attempt)
                .param("owner", owner)
                .param("leaseUntil", Timestamp.from(leaseExpiresAt))
                .param("now", Timestamp.from(now))
                .param("documentId", job.documentId())
                .update();
        jdbc.sql("""
                        UPDATE documents
                        SET status = 'PROCESSING',
                            attempt_count = :attempt,
                            next_attempt_at = NULL,
                            updated_at = :now
                        WHERE id = :documentId
                        """)
                .param("attempt", attempt)
                .param("now", Timestamp.from(now))
                .param("documentId", job.documentId())
                .update();

        return Optional.of(new ClaimedJob(
                job.documentId(),
                job.tenantId(),
                job.sourceName(),
                job.contentType(),
                job.bytes(),
                owner,
                attempt,
                "PROCESSING".equals(job.previousState())));
    }

    public void assertCurrentClaim(ClaimedJob claim) {
        int locked = jdbc.sql("""
                        SELECT 1
                        FROM ingestion_jobs
                        WHERE document_id = :documentId
                          AND state = 'PROCESSING'
                          AND lease_owner = :owner
                          AND attempt_count = :attempt
                        FOR UPDATE
                        """)
                .param("documentId", claim.documentId())
                .param("owner", claim.leaseOwner())
                .param("attempt", claim.attempt())
                .query(Integer.class)
                .optional()
                .orElse(0);
        if (locked == 0) {
            throw new IllegalStateException("Ingestion lease is no longer current for " + claim.documentId());
        }
    }

    public void complete(ClaimedJob claim) {
        Instant now = Instant.now();
        int updated = jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET state = 'COMPLETED',
                            staged_bytes = NULL,
                            lease_owner = NULL,
                            lease_expires_at = NULL,
                            next_attempt_at = :now,
                            last_error = NULL,
                            completed_at = :now,
                            updated_at = :now
                        WHERE document_id = :documentId
                          AND state = 'PROCESSING'
                          AND lease_owner = :owner
                          AND attempt_count = :attempt
                        """)
                .param("now", Timestamp.from(now))
                .param("documentId", claim.documentId())
                .param("owner", claim.leaseOwner())
                .param("attempt", claim.attempt())
                .update();
        if (updated != 1) {
            throw new IllegalStateException("Ingestion lease changed before completion for " + claim.documentId());
        }
        jdbc.sql("""
                        UPDATE documents
                        SET status = 'COMPLETED',
                            last_error = NULL,
                            next_attempt_at = NULL,
                            attempt_count = :attempt,
                            completed_at = :now,
                            updated_at = :now
                        WHERE id = :documentId
                        """)
                .param("attempt", claim.attempt())
                .param("now", Timestamp.from(now))
                .param("documentId", claim.documentId())
                .update();
    }

    @Transactional
    public boolean recordFailure(ClaimedJob claim, String error, boolean terminal, Instant nextAttemptAt) {
        Instant now = Instant.now();
        String safeError = truncate(error);
        int updated = jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET state = :state,
                            staged_bytes = CASE WHEN CAST(:terminal AS boolean)
                                                THEN NULL ELSE staged_bytes END,
                            lease_owner = NULL,
                            lease_expires_at = NULL,
                            next_attempt_at = :nextAttempt,
                            last_error = :error,
                            completed_at = CASE WHEN CAST(:terminal AS boolean)
                                                THEN CAST(:now AS timestamptz) ELSE NULL END,
                            updated_at = :now
                        WHERE document_id = :documentId
                          AND state = 'PROCESSING'
                          AND lease_owner = :owner
                          AND attempt_count = :attempt
                        """)
                .param("state", terminal ? "FAILED" : "PENDING")
                .param("nextAttempt", Timestamp.from(terminal ? now : nextAttemptAt))
                .param("terminal", terminal)
                .param("now", Timestamp.from(now))
                .param("error", safeError)
                .param("documentId", claim.documentId())
                .param("owner", claim.leaseOwner())
                .param("attempt", claim.attempt())
                .update();
        if (updated == 0) {
            return false;
        }
        jdbc.sql("""
                        UPDATE documents
                        SET status = :state,
                            last_error = :error,
                            next_attempt_at = CASE WHEN CAST(:terminal AS boolean)
                                                  THEN NULL
                                                  ELSE CAST(:nextAttempt AS timestamptz) END,
                            attempt_count = :attempt,
                            completed_at = CASE WHEN CAST(:terminal AS boolean)
                                                THEN CAST(:now AS timestamptz) ELSE NULL END,
                            updated_at = :now
                        WHERE id = :documentId
                        """)
                .param("state", terminal ? "FAILED" : "PENDING")
                .param("error", safeError)
                .param("nextAttempt", Timestamp.from(terminal ? now : nextAttemptAt))
                .param("terminal", terminal)
                .param("now", Timestamp.from(now))
                .param("attempt", claim.attempt())
                .param("documentId", claim.documentId())
                .update();
        return true;
    }

    @Transactional
    public RecoveryResult recoverExpiredLeases(int maxAttempts) {
        return jdbc.sql("""
                        WITH exhausted AS (
                            UPDATE ingestion_jobs
                            SET state = 'FAILED',
                                staged_bytes = NULL,
                                lease_owner = NULL,
                                lease_expires_at = NULL,
                                next_attempt_at = now(),
                                last_error = :exhaustedError,
                                completed_at = now(),
                                updated_at = now()
                            WHERE state = 'PROCESSING'
                              AND lease_expires_at <= now()
                              AND attempt_count >= :maxAttempts
                            RETURNING document_id, attempt_count, last_error
                        ),
                        exhausted_documents AS (
                            UPDATE documents d
                            SET status = 'FAILED',
                                next_attempt_at = NULL,
                                attempt_count = exhausted.attempt_count,
                                last_error = exhausted.last_error,
                                completed_at = now(),
                                updated_at = now()
                            FROM exhausted
                            WHERE d.id = exhausted.document_id
                            RETURNING d.id
                        ),
                        recovered AS (
                            UPDATE ingestion_jobs
                            SET state = 'PENDING',
                                lease_owner = NULL,
                                lease_expires_at = NULL,
                                next_attempt_at = now(),
                                updated_at = now()
                            WHERE state = 'PROCESSING'
                              AND lease_expires_at <= now()
                              AND attempt_count < :maxAttempts
                            RETURNING document_id, attempt_count
                        ),
                        recovered_documents AS (
                            UPDATE documents d
                            SET status = 'PENDING',
                                next_attempt_at = now(),
                                attempt_count = recovered.attempt_count,
                                updated_at = now()
                            FROM recovered
                            WHERE d.id = recovered.document_id
                            RETURNING d.id
                        )
                        SELECT
                            (SELECT COUNT(*) FROM recovered_documents) AS recovered,
                            (SELECT COUNT(*) FROM exhausted_documents) AS failed
                        """)
                .param("maxAttempts", maxAttempts)
                        .param("exhaustedError",
                                "Lease expired after the maximum of " + maxAttempts + " attempts")
                .query((rs, rowNum) -> new RecoveryResult(
                        rs.getInt("recovered"), rs.getInt("failed")))
                .single();
    }

    public QueueDepth queueDepth() {
        return jdbc.sql("""
                        SELECT
                            COUNT(*) FILTER (WHERE state = 'PENDING') AS pending,
                            COUNT(*) FILTER (WHERE state = 'PROCESSING') AS processing
                        FROM ingestion_jobs
                        """)
                .query((rs, rowNum) -> new QueueDepth(
                        rs.getLong("pending"),
                        rs.getLong("processing")))
                .single();
    }

    @Transactional
    public int clearExpiredStagedBytes(Instant cutoff) {
        return jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET staged_bytes = NULL,
                            updated_at = now()
                        WHERE staged_bytes IS NOT NULL
                          AND state IN ('COMPLETED', 'FAILED')
                          AND updated_at <= :cutoff
                        """)
                .param("cutoff", Timestamp.from(cutoff))
                .update();
    }

    private void failExhaustedLease(JobCandidate job, int maxAttempts) {
        Instant now = Instant.now();
        String error = "Lease expired after the maximum of " + maxAttempts + " attempts";
        jdbc.sql("""
                        UPDATE ingestion_jobs
                        SET state = 'FAILED',
                            staged_bytes = NULL,
                            lease_owner = NULL,
                            lease_expires_at = NULL,
                            next_attempt_at = :now,
                            last_error = :error,
                            completed_at = :now,
                            updated_at = :now
                        WHERE document_id = :documentId
                        """)
                .param("now", Timestamp.from(now))
                .param("error", error)
                .param("documentId", job.documentId())
                .update();
        jdbc.sql("""
                        UPDATE documents
                        SET status = 'FAILED',
                            last_error = :error,
                            next_attempt_at = NULL,
                            attempt_count = :attempt,
                            completed_at = :now,
                            updated_at = :now
                        WHERE id = :documentId
                        """)
                .param("error", error)
                .param("attempt", job.attempt())
                .param("now", Timestamp.from(now))
                .param("documentId", job.documentId())
                .update();
    }

    private static String truncate(String error) {
        if (error == null || error.isBlank()) {
            return "Unknown ingestion failure";
        }
        return error.length() <= MAX_ERROR_LENGTH
                ? error
                : error.substring(0, MAX_ERROR_LENGTH);
    }

    public record QueueDepth(long pending, long processing) {}

    public record RecoveryResult(int recovered, int failed) {}

    public record ClaimedJob(
            UUID documentId,
            String tenantId,
            String sourceName,
            String contentType,
            byte[] bytes,
            UUID leaseOwner,
            int attempt,
            boolean recovered
    ) {}

    private record JobCandidate(
            UUID documentId,
            String tenantId,
            String sourceName,
            String contentType,
            byte[] bytes,
            int attempt,
            String previousState
    ) {}
}
