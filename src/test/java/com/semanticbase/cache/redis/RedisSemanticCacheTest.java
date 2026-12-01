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
        String pattern = CacheKeys.exactKeyPattern("t1");
        String t10Key = CacheKeys.exactKey("t10", "q");
        // Redis glob '*' == regex '.*' here; no other glob chars in these keys.
        assertThat(t10Key.matches(pattern.replace("*", ".*"))).isFalse();
        assertThat(CacheKeys.exactKey("t1", "q").matches(pattern.replace("*", ".*"))).isTrue();
    }

    @Test
    void purgePatternEscapesRedisGlobCharacters() {
        assertThat(CacheKeys.exactKeyPattern("tenant*1?[x]"))
                .isEqualTo("sb:cache:exact:tenant\\*1\\?\\[x\\]:0:*");
    }

    @Test
    void purgeScansKeysInsteadOfBlockingWithKeysCommand() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        Cursor<String> cursor = mock(Cursor.class);
        AtomicInteger index = new AtomicInteger();
        when(redis.scan(any(ScanOptions.class))).thenReturn(cursor);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(CacheKeys.generationKey("tenant"))).thenReturn("0");
        when(values.increment(CacheKeys.generationKey("tenant"))).thenReturn(1L);
        when(cursor.hasNext()).thenAnswer(invocation -> index.get() < 2);
        when(cursor.next()).thenAnswer(invocation -> "key-" + index.getAndIncrement());
        when(redis.delete(anyCollection())).thenReturn(2L);
        when(redis.delete(CacheKeys.semanticListKey("tenant"))).thenReturn(true);

        CacheProperties props = new CacheProperties(
                true, Duration.ofMinutes(1), new CacheProperties.Semantic(0.97d, 10));
        RedisSemanticCache cache = new RedisSemanticCache(
                redis, mock(EmbeddingModel.class), new ObjectMapper(), props, new SimpleMeterRegistry());

        assertThat(cache.purge("tenant")).isEqualTo(3L);
        verify(redis, never()).keys(any(String.class));
        verify(redis).delete(org.mockito.ArgumentMatchers.<Collection<String>>argThat(
                keys -> keys.size() == 2));
        verify(cursor).close();
    }

    private static org.assertj.core.data.Offset<Double> within(double v) {
        return org.assertj.core.data.Offset.offset(v);
    }
}
