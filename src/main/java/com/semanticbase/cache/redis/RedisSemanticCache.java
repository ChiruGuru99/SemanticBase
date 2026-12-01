package com.semanticbase.cache.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.semanticbase.cache.CacheProperties;
import com.semanticbase.cache.CachedAnswer;
import com.semanticbase.cache.SemanticCache;
import com.semanticbase.config.ProtectionProperties;
import com.semanticbase.provider.ProviderResilience;
import com.semanticbase.retrieval.api.dto.Citation;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class RedisSemanticCache implements SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(RedisSemanticCache.class);
    private static final int PURGE_BATCH_SIZE = 100;

    private final StringRedisTemplate redis;
    private final EmbeddingModel embeddingModel;
    private final ObjectMapper objectMapper;
    private final CacheProperties props;
    private final MeterRegistry meterRegistry;
    private final ProviderResilience providers;

    public RedisSemanticCache(StringRedisTemplate redis,
                              EmbeddingModel embeddingModel,
                              ObjectMapper objectMapper,
                              CacheProperties props,
                              MeterRegistry meterRegistry) {
        this(redis, embeddingModel, objectMapper, props, meterRegistry,
                new ProviderResilience(new ProtectionProperties(), meterRegistry));
    }

    @Autowired
    public RedisSemanticCache(StringRedisTemplate redis,
                              EmbeddingModel embeddingModel,
                              ObjectMapper objectMapper,
                              CacheProperties props,
                              MeterRegistry meterRegistry,
                              ProviderResilience providers) {
        this.redis = redis;
        this.embeddingModel = embeddingModel;
        this.objectMapper = objectMapper;
        this.props = props;
        this.meterRegistry = meterRegistry;
        this.providers = providers;
    }

    @Override
    public Optional<CachedAnswer> lookup(String tenantId, String query) {
        return lookup(tenantId, generation(tenantId), query);
    }

    @Override
    public Optional<CachedAnswer> lookup(String tenantId, long generation, String query) {
        if (!props.enabled() || query == null || query.isBlank()) {
            return Optional.empty();
        }

        try {
            String exact = redis.opsForValue().get(CacheKeys.exactKey(tenantId, generation, query));
            if (exact != null) {
                CachedRecord rec = objectMapper.readValue(exact, CachedRecord.class);
                meterRegistry.counter("semanticbase.cache.hit", "tier", "exact").increment();
                return Optional.of(new CachedAnswer(rec.answer(), rec.citations(), CachedAnswer.Tier.EXACT));
            }

            float[] qEmb = providers.embedding("embedding.cache_lookup",
                    () -> embeddingModel.embed(query));
            String listKey = CacheKeys.semanticListKey(tenantId, generation);
            List<String> entries = redis.opsForList().range(listKey, 0, -1);
            if (entries == null || entries.isEmpty()) {
                meterRegistry.counter("semanticbase.cache.miss").increment();
                return Optional.empty();
            }

            double bestSim = -1d;
            CachedRecord best = null;
            double threshold = props.semantic().threshold();
            for (String entry : entries) {
                CachedRecord rec = objectMapper.readValue(entry, CachedRecord.class);
                double sim = cosine(qEmb, rec.embedding());
                if (sim >= threshold && sim > bestSim) {
                    bestSim = sim;
                    best = rec;
                }
            }

            if (best != null) {
                meterRegistry.counter("semanticbase.cache.hit", "tier", "semantic").increment();
                log.debug("Semantic cache hit: similarity={} threshold={}", bestSim, threshold);
                return Optional.of(new CachedAnswer(best.answer(), best.citations(), CachedAnswer.Tier.SEMANTIC));
            }

            meterRegistry.counter("semanticbase.cache.miss").increment();
            return Optional.empty();
        } catch (Exception e) {
            log.warn("Cache lookup failed; treating as miss", e);
            meterRegistry.counter("semanticbase.cache.error", "op", "lookup").increment();
            return Optional.empty();
        }
    }

    @Override
    public void store(String tenantId, String query, String answer, List<Citation> citations) {
        store(tenantId, generation(tenantId), query, answer, citations);
    }

    @Override
    public void store(String tenantId, long generation, String query,
                      String answer, List<Citation> citations) {
        if (!props.enabled() || query == null || query.isBlank() || answer == null || answer.isBlank()) {
            return;
        }
        try {
            float[] qEmb = providers.embedding("embedding.cache_store",
                    () -> embeddingModel.embed(query));
            CachedRecord record = new CachedRecord(query, answer, citations, qEmb, Instant.now());
            String json = objectMapper.writeValueAsString(record);

            redis.opsForValue().set(
                    CacheKeys.exactKey(tenantId, generation, query), json, props.ttl());

            String listKey = CacheKeys.semanticListKey(tenantId, generation);
            redis.opsForList().leftPush(listKey, json);
            redis.opsForList().trim(listKey, 0, props.semantic().maxEntriesPerTenant() - 1);
            redis.expire(listKey, props.ttl());
        } catch (JsonProcessingException e) {
            log.warn("Cache store serialization failed", e);
            meterRegistry.counter("semanticbase.cache.error", "op", "store").increment();
        } catch (Exception e) {
            log.warn("Cache store failed", e);
            meterRegistry.counter("semanticbase.cache.error", "op", "store").increment();
        }
    }

    @Override
    public long purge(String tenantId) {
        if (!props.enabled()) {
            return 0L;
        }
        try {
            String generationValue = redis.opsForValue().get(CacheKeys.generationKey(tenantId));
            long previousGeneration = generationValue == null ? 0L : Long.parseLong(generationValue);
            Long nextGeneration = redis.opsForValue().increment(CacheKeys.generationKey(tenantId));
            if (nextGeneration == null) {
                throw new IllegalStateException("Redis generation increment returned no value");
            }
            long deleted = 0L;
            ScanOptions options = ScanOptions.scanOptions()
                    .match(CacheKeys.exactKeyPattern(tenantId, previousGeneration))
                    .count(PURGE_BATCH_SIZE)
                    .build();
            try (var cursor = redis.scan(options)) {
                List<String> batch = new ArrayList<>(PURGE_BATCH_SIZE);
                while (cursor.hasNext()) {
                    batch.add(cursor.next());
                    if (batch.size() == PURGE_BATCH_SIZE) {
                        deleted += delete(batch);
                        batch.clear();
                    }
                }
                if (!batch.isEmpty()) {
                    deleted += delete(batch);
                }
            }
            boolean semanticDeleted = Boolean.TRUE.equals(
                    redis.delete(CacheKeys.semanticListKey(tenantId, previousGeneration)));
            return deleted + (semanticDeleted ? 1L : 0L);
        } catch (Exception e) {
            meterRegistry.counter("semanticbase.cache.error", "op", "purge").increment();
            throw new IllegalStateException("Cache purge failed for tenant " + tenantId, e);
        }
    }

    @Override
    public long generation(String tenantId) {
        if (!props.enabled()) {
            return 0L;
        }
        try {
            String value = redis.opsForValue().get(CacheKeys.generationKey(tenantId));
            return value == null ? 0L : Long.parseLong(value);
        } catch (Exception e) {
            log.warn("Cache generation lookup failed for tenant {}; using generation zero", tenantId, e);
            meterRegistry.counter("semanticbase.cache.error", "op", "generation").increment();
            return 0L;
        }
    }

    private long delete(List<String> keys) {
        Long deleted = redis.delete(keys);
        return deleted == null ? 0L : deleted;
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return -1d;
        double dot = 0d;
        double na = 0d;
        double nb = 0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0d || nb == 0d) return -1d;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
