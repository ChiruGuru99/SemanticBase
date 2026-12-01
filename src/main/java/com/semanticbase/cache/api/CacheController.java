package com.semanticbase.cache.api;

import com.semanticbase.cache.SemanticCache;
import com.semanticbase.cache.TenantCacheGenerationRepository;
import com.semanticbase.security.TenantResolver;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/cache")
public class CacheController {

    private final SemanticCache cache;
    private final TenantCacheGenerationRepository generations;
    private final TenantResolver tenants;

    public CacheController(SemanticCache cache,
                           TenantCacheGenerationRepository generations,
                           TenantResolver tenants) {
        this.cache = cache;
        this.generations = generations;
        this.tenants = tenants;
    }

    @DeleteMapping
    public Map<String, Object> purge() {
        String tenant = tenants.currentTenant();
        generations.advance(tenant);
        long deleted = cache.purge(tenant);
        return Map.of("tenantId", tenant, "deleted", deleted);
    }
}
