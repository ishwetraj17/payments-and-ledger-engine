package com.shwetraj.platform.dedup;

import com.shwetraj.platform.redis.RedisKeyFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link BusinessEffectDedupService}.
 *
 * Covers: Redis HIT → DUPLICATE (with metric), Redis MISS + DB INSERT → NEW (with metric),
 * concurrent INSERT race → DUPLICATE (with metric), Redis unavailable → DB fallback (with metric),
 * and the read-only isKnownDuplicate path.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("BusinessEffectDedupService Unit Tests")
class BusinessEffectDedupServiceTest {

    @Mock private ObjectProvider<StringRedisTemplate> templateProvider;
    @Mock private RedisKeyFactory                     keyFactory;
    @Mock private BusinessEffectFingerprintRepository repository;
    @Mock private StringRedisTemplate                 template;
    @Mock private ValueOperations<String, String>     valueOps;

    private SimpleMeterRegistry     registry;
    private BusinessEffectDedupService dedupService;

    private static final String EFFECT    = BusinessEffectType.PAYMENT_CAPTURE_SUCCESS;
    private static final String FP        = "abc123fingerprint456789012345678901234567890123456789012345";
    private static final String REDIS_KEY = "dev:payments-ledger:dedup:biz:payment_capture_success:" + FP;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        dedupService = new BusinessEffectDedupService(templateProvider, keyFactory, repository, registry);
        dedupService.initMetrics();

        when(keyFactory.bizEffectDedupKey(anyString(), anyString())).thenReturn(REDIS_KEY);
        when(templateProvider.getIfAvailable()).thenReturn(template);
        when(template.opsForValue()).thenReturn(valueOps);
    }

    // ── Redis HIT ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("testDuplicate_returnsImmediatelyOnRedisHit — metric dedup.check.result{tier=redis,result=hit} incremented")
    void testDuplicate_returnsImmediatelyOnRedisHit() {
        when(valueOps.setIfAbsent(eq(REDIS_KEY), eq("1"), any())).thenReturn(false);

        DedupResult result = dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 1L);

        assertThat(result).isEqualTo(DedupResult.DUPLICATE);
        verifyNoInteractions(repository);
        assertThat(registry.find("dedup.check.result")
                .tag("tier", "redis").tag("result", "hit").counter().count()).isEqualTo(1.0);
    }

    // ── Redis MISS + DB INSERT → NEW ───────────────────────────────────────

    @Test
    @DisplayName("testNew_insertsAndReturnsNew — saveAndFlush called, metric dedup.check.result{tier=db,result=new} incremented")
    void testNew_insertsAndReturnsNew() {
        when(valueOps.setIfAbsent(eq(REDIS_KEY), eq("1"), any())).thenReturn(true);
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        DedupResult result = dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 42L);

        assertThat(result).isEqualTo(DedupResult.NEW);
        verify(repository).saveAndFlush(argThat(saved ->
                EFFECT.equals(saved.getEffectType()) &&
                FP.equals(saved.getFingerprint()) &&
                "PAYMENT".equals(saved.getReferenceType()) &&
                Long.valueOf(42L).equals(saved.getReferenceId())
        ));
        verify(repository, never()).save(any());
        assertThat(registry.find("dedup.check.result")
                .tag("tier", "db").tag("result", "new").counter().count()).isEqualTo(1.0);
    }

    // ── Concurrent INSERT race ─────────────────────────────────────────────

    @Test
    @DisplayName("testConcurrentInsert_onlyOneWins — DataIntegrityViolationException caught, returns DUPLICATE with metric")
    void testConcurrentInsert_onlyOneWins() {
        when(valueOps.setIfAbsent(eq(REDIS_KEY), eq("1"), any())).thenReturn(true);
        when(repository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("duplicate key"));

        DedupResult result = dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 99L);

        assertThat(result).isEqualTo(DedupResult.DUPLICATE);
        assertThat(registry.find("dedup.check.result")
                .tag("tier", "db").tag("result", "duplicate").counter().count()).isEqualTo(1.0);
    }

    // ── Redis unavailable ─────────────────────────────────────────────────

    @Test
    @DisplayName("testRedisUnavailable_fallsThrough — exception during Redis check increments unavailable metric, falls to DB")
    void testRedisUnavailable_fallsThrough() {
        when(valueOps.setIfAbsent(eq(REDIS_KEY), eq("1"), any()))
                .thenThrow(new RuntimeException("Redis connection refused"));
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        DedupResult result = dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 1L);

        assertThat(result).isEqualTo(DedupResult.NEW);
        verify(repository).saveAndFlush(any());
        assertThat(registry.find("dedup.check.result")
                .tag("tier", "redis").tag("result", "unavailable").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("dedup.check.result")
                .tag("tier", "db").tag("result", "new").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("Redis provider returns null (unavailable) — falls through to DB saveAndFlush")
    void redisProviderNull_fallsThroughToDb() {
        when(templateProvider.getIfAvailable()).thenReturn(null);
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        DedupResult result = dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 1L);

        assertThat(result).isEqualTo(DedupResult.NEW);
        verify(repository).saveAndFlush(any());
    }

    // ── No pre-check SELECT ───────────────────────────────────────────────

    @Test
    @DisplayName("existsByEffectTypeAndFingerprint is never called — TOCTOU pre-check removed")
    void noPreCheck_existsByNeverCalled() {
        when(valueOps.setIfAbsent(eq(REDIS_KEY), eq("1"), any())).thenReturn(true);
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        dedupService.checkAndRecord(EFFECT, FP, "PAYMENT", 1L);

        verify(repository, never()).existsByEffectTypeAndFingerprint(anyString(), anyString());
    }

    // ── isKnownDuplicate ──────────────────────────────────────────────────

    @Test
    @DisplayName("isKnownDuplicate returns true when Redis marker exists")
    void isKnownDuplicate_redisHit() {
        when(template.hasKey(REDIS_KEY)).thenReturn(true);

        assertThat(dedupService.isKnownDuplicate(EFFECT, FP)).isTrue();
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("isKnownDuplicate returns false when Redis and DB both miss")
    void isKnownDuplicate_bothMiss() {
        when(template.hasKey(REDIS_KEY)).thenReturn(false);
        when(repository.existsByEffectTypeAndFingerprint(EFFECT, FP)).thenReturn(false);

        assertThat(dedupService.isKnownDuplicate(EFFECT, FP)).isFalse();
    }
}
