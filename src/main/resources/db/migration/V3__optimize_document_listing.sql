CREATE INDEX IF NOT EXISTS idx_documents_tenant_created_at
    ON documents (tenant_id, created_at DESC);

DROP INDEX IF EXISTS idx_documents_tenant;
