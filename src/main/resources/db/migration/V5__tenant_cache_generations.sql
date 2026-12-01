CREATE TABLE tenant_cache_generations (
    tenant_id  VARCHAR(64) PRIMARY KEY,
    generation BIGINT      NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
