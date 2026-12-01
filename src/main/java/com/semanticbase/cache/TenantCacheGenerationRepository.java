package com.semanticbase.cache;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class TenantCacheGenerationRepository {

    private final JdbcClient jdbc;

    public TenantCacheGenerationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long current(String tenantId) {
        try {
            return jdbc.sql("""
                            SELECT generation
                            FROM tenant_cache_generations
                            WHERE tenant_id = :tenant
                            """)
                    .param("tenant", tenantId)
                    .query(Long.class)
                    .single();
        } catch (EmptyResultDataAccessException e) {
            return 0L;
        }
    }

    @Transactional
    public long advance(String tenantId) {
        return jdbc.sql("""
                        INSERT INTO tenant_cache_generations (tenant_id, generation, updated_at)
                        VALUES (:tenant, 1, now())
                        ON CONFLICT (tenant_id) DO UPDATE
                        SET generation = tenant_cache_generations.generation + 1,
                            updated_at = now()
                        RETURNING generation
                        """)
                .param("tenant", tenantId)
                .query(Long.class)
                .single();
    }
}
