ALTER TABLE documents
    ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN last_error TEXT,
    ADD COLUMN next_attempt_at TIMESTAMPTZ,
    ADD COLUMN completed_at TIMESTAMPTZ;

CREATE TABLE ingestion_jobs (
    document_id UUID PRIMARY KEY REFERENCES documents(id) ON DELETE CASCADE,
    state VARCHAR(32) NOT NULL DEFAULT 'PENDING'
        CHECK (state IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED')),
    staged_bytes BYTEA,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    lease_owner UUID,
    lease_expires_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error TEXT,
    started_at TIMESTAMPTZ,
    completed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (
        (state = 'PROCESSING' AND lease_owner IS NOT NULL AND lease_expires_at IS NOT NULL)
        OR (state <> 'PROCESSING' AND lease_owner IS NULL AND lease_expires_at IS NULL)
    )
);

CREATE INDEX idx_ingestion_jobs_ready
    ON ingestion_jobs(state, next_attempt_at)
    WHERE state IN ('PENDING', 'PROCESSING');

CREATE INDEX idx_ingestion_jobs_staged_retention
    ON ingestion_jobs(updated_at)
    WHERE staged_bytes IS NOT NULL AND state IN ('COMPLETED', 'FAILED');

-- Work created before durable staging cannot be recovered after a restart. Surface it as terminal
-- rather than leaving rows permanently PENDING/PROCESSING.
DELETE FROM chunks c
USING documents d
WHERE d.status IN ('PENDING', 'PROCESSING')
  AND c.metadata->>'document_id' = d.id::text;

UPDATE documents
SET status = 'FAILED',
    last_error = 'Durable ingestion metadata is unavailable for work created before migration V4',
    attempt_count = GREATEST(attempt_count, 1),
    completed_at = COALESCE(completed_at, now()),
    updated_at = now()
WHERE status IN ('PENDING', 'PROCESSING');
