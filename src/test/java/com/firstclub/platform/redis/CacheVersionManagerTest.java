package com.firstclub.platform.redis;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CacheVersionManagerTest {

    @Mock StringRedisTemplate redisTemplate;
    @Mock ValueOperations<String, String> valueOps;

    SimpleMeterRegistry registry;
    CacheVersionManager manager;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        manager = new CacheVersionManager(redisTemplate, registry);
        manager.registerMetrics();
    }

    @Test
    void bump_returnsNewVersion_andIncrementsCounter() {
        when(valueOps.increment("fc:cv:merchant:42")).thenReturn(3L);

        long version = manager.bump("merchant", "42");

        assertThat(version).isEqualTo(3L);
        verify(redisTemplate).expire(eq("fc:cv:merchant:42"), eq(CacheVersionManager.VERSION_TTL));
        assertThat(registry.counter("cache.version.bump.total").count()).isEqualTo(1.0);
    }

    @Test
    void bump_nullReturnFromRedis_returnsOne() {
        when(valueOps.increment(any())).thenReturn(null);

        long version = manager.bump("merchant", "99");

        assertThat(version).isEqualTo(1L);
        assertThat(registry.counter("cache.version.bump.total").count()).isEqualTo(1.0);
    }

    @Test
    void bump_redisException_returnZero_andIncrementsFailed() {
        doThrow(new RuntimeException("connection refused")).when(valueOps).increment(any());

        long version = manager.bump("merchant", "1");

        assertThat(version).isEqualTo(0L);
        assertThat(registry.counter("cache.version.bump.failed.total").count()).isEqualTo(1.0);
        assertThat(registry.counter("cache.version.bump.total").count()).isEqualTo(0.0);
    }

    @Test
    void currentVersion_parsesValueCorrectly() {
        when(valueOps.get("fc:cv:plan:5")).thenReturn("7");

        long version = manager.currentVersion("plan", "5");

        assertThat(version).isEqualTo(7L);
    }

    @Test
    void currentVersion_missingKey_returnsZero() {
        when(valueOps.get(any())).thenReturn(null);

        long version = manager.currentVersion("plan", "999");

        assertThat(version).isEqualTo(0L);
    }

    @Test
    void currentVersion_redisException_returnsZero_andIncrementsReadFailed() {
        doThrow(new RuntimeException("timeout")).when(valueOps).get(any());

        long version = manager.currentVersion("plan", "1");

        assertThat(version).isEqualTo(0L);
        assertThat(registry.counter("cache.version.read.failed.total").count()).isEqualTo(1.0);
    }

    @Test
    void versionedCacheKey_buildsCanonicalKey() {
        String key = manager.versionedCacheKey("merchant", "42", 7L);

        assertThat(key).isEqualTo("fc:cache:merchant:42:v7");
    }

    @Test
    void versionKey_buildsPrefix() {
        when(valueOps.increment("fc:cv:subscription:10")).thenReturn(1L);
        manager.bump("subscription", "10");

        verify(valueOps).increment("fc:cv:subscription:10");
    }
}
