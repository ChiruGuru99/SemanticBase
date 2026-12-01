package com.semanticbase.cache.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.semanticbase.cache.CacheProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisSemanticCacheTest {

    @Test
    void cosineOfIdenticalVectorsIsOne() {
        float[] v = {1f, 0f, 0f, 0f};
        assertThat(RedisSemanticCache.cosine(v, v)).isCloseTo(1.0d, within(1e-6));
    }

    @Test
    void cosineOfOrthogonalVectorsIsZero() {
        float[] a = {1f, 0f, 0f};
        float[] b = {0f, 1f, 0f};
        assertThat(RedisSemanticCache.cosine(a, b)).isCloseTo(0d, within(1e-6));
    }

    @Test
    void cosineOfOppositeVectorsIsMinusOne() {
        float[] a = {1f, 1f};
        float[] b = {-1f, -1f};
        assertThat(RedisSemanticCache.cosine(a, b)).isCloseTo(-1.0d, within(1e-6));
    }

    @Test
    void cosineSentinelOnNullOrLengthMismatch() {
        assertThat(RedisSemanticCache.cosine(null, new float[]{1f})).isEqualTo(-1d);
        assertThat(RedisSemanticCache.cosine(new float[]{1f}, null)).isEqualTo(-1d);
        assertThat(RedisSemanticCache.cosine(new float[]{1f}, new float[]{1f, 2f})).isEqualTo(-1d);
    }

    @Test
    void cosineSentinelOnZeroVector() {
        assertThat(RedisSemanticCache.cosine(new float[]{0f, 0f}, new float[]{1f, 1f})).isEqualTo(-1d);
    }

    @Test
    void normalizeCollapsesWhitespace() {
        assertThat(CacheKeys.normalize("  Hello   World\t!  ")).isEqualTo("hello world !");
        assertThat(CacheKeys.normalize(null)).isEmpty();
    }

    @Test
    void exactKeyVariesByTenant() {
        String a = CacheKeys.exactKey("t1", "what is X?");
        String b = CacheKeys.exactKey("t2", "what is X?");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void exactKeyStableForEquivalentNormalizedQueries() {
        String a = CacheKeys.exactKey("t1", "What is X?");
        String b = CacheKeys.exactKey("t1", "  what  is  x?  ");
        assertThat(a).isEqualTo(b);
    }

    @Test
    void purgePatternDoesNotMatchTenantsSharingAPrefix() {
        String pattern = CacheKeys.exactTenantPattern("t1");
        assertThat(CacheKeys.exactKey("t10", "q")).doesNotContain(
                CacheKeys.exactTenantPattern("t1").replace(":*", ":"));
        assertThat(CacheKeys.exactKey("t1:other", "q")).doesNotContain(
                CacheKeys.exactTenantPattern("t1").replace(":*", ":"));
        assertThat(pattern).doesNotContain("t1");
    }

    @Test
    void purgePatternEscapesRedisGlobCharacters() {
        assertThat(CacheKeys.exactTenantPattern("tenant*1?[x]"))
                .matches("sb:cache:exact:[0-9a-f]{64}:\\*");
    }

    @Test
    void purgeScansKeysInsteadOfBlockingWithKeysCommand() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        Cursor<String> exactCursor = mock(Cursor.class);
        Cursor<String> semanticCursor = mock(Cursor.class);
        AtomicInteger exactIndex = new AtomicInteger();
        AtomicInteger semanticIndex = new AtomicInteger();
        when(redis.scan(any(ScanOptions.class)))
                .thenReturn(exactCursor, semanticCursor);
        when(exactCursor.hasNext()).thenAnswer(invocation -> exactIndex.get() < 2);
        when(exactCursor.next()).thenAnswer(invocation -> "exact-" + exactIndex.getAndIncrement());
        when(semanticCursor.hasNext()).thenAnswer(invocation -> semanticIndex.get() < 1);
        when(semanticCursor.next()).thenAnswer(invocation -> "semantic-" + semanticIndex.getAndIncrement());
        when(redis.delete(anyCollection())).thenReturn(2L);

        CacheProperties props = new CacheProperties(
                true, Duration.ofMinutes(1), new CacheProperties.Semantic(0.97d, 10));
        RedisSemanticCache cache = new RedisSemanticCache(
                redis, mock(EmbeddingModel.class), new ObjectMapper(), props, new SimpleMeterRegistry());

        assertThat(cache.purge("tenant")).isEqualTo(4L);
        verify(redis, never()).keys(any(String.class));
        verify(redis).delete(org.mockito.ArgumentMatchers.<Collection<String>>argThat(
                keys -> keys.size() == 2));
        verify(exactCursor).close();
        verify(semanticCursor).close();
    }

    private static org.assertj.core.data.Offset<Double> within(double v) {
        return org.assertj.core.data.Offset.offset(v);
    }
}
