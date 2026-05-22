package com.firstclub.platform.idempotency.service;

import com.firstclub.platform.idempotency.CachedIdempotencyResponse;
import com.firstclub.platform.idempotency.IdempotencyProcessingMarker;
import com.firstclub.platform.idempotency.IdempotencyResponseEnvelope;
import com.firstclub.platform.idempotency.RedisIdempotencyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IdempotencyResponseCacheTest {

    @Mock RedisIdempotencyStore redisStore;

    IdempotencyResponseCache cache;

    @BeforeEach
    void setUp() {
        cache = new IdempotencyResponseCache(redisStore);
        ReflectionTestUtils.setField(cache, "fallbackMode",
                IdempotencyResponseCache.RedisFallbackMode.DEGRADE_TO_DB);
    }

    private IdempotencyResponseEnvelope envelope() {
        return new IdempotencyResponseEnvelope("hash-1", "POST:/api/v1/subs", 200, "{}", "application/json");
    }

    private CachedIdempotencyResponse response() {
        return new CachedIdempotencyResponse("hash-1", "POST:/api/v1/subs", 200, "{}", "application/json", null);
    }

    // ── isAvailable ──────────────────────────────────────────────────────────

    @Test
    void isAvailable_delegatesToStore() {
        when(redisStore.isEnabled()).thenReturn(true);
        assertThat(cache.isAvailable()).isTrue();
    }

    @Test
    void isAvailable_storeDisabled_returnsFalse() {
        when(redisStore.isEnabled()).thenReturn(false);
        assertThat(cache.isAvailable()).isFalse();
    }

    // ── get ──────────────────────────────────────────────────────────────────

    @Nested
    class GetTests {

        @Test
        void get_redisDisabled_returnsEmpty() {
            when(redisStore.isEnabled()).thenReturn(false);
            assertThat(cache.get("merch-1", "key-1")).isEmpty();
            verify(redisStore, never()).tryGetCachedResponse(any(), any());
        }

        @Test
        void get_cacheHit_returnsMappedResponse() {
            when(redisStore.isEnabled()).thenReturn(true);
            when(redisStore.tryGetCachedResponse("merch-1", "key-1"))
                    .thenReturn(Optional.of(envelope()));

            Optional<CachedIdempotencyResponse> result = cache.get("merch-1", "key-1");

            assertThat(result).isPresent();
            CachedIdempotencyResponse r = result.get();
            assertThat(r.requestHash()).isEqualTo("hash-1");
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.endpointSignature()).isEqualTo("POST:/api/v1/subs");
            assertThat(r.originalAt()).isNull();
        }

        @Test
        void get_cacheMiss_returnsEmpty() {
            when(redisStore.isEnabled()).thenReturn(true);
            when(redisStore.tryGetCachedResponse("merch-1", "key-miss"))
                    .thenReturn(Optional.empty());

            assertThat(cache.get("merch-1", "key-miss")).isEmpty();
        }
    }

    // ── put ──────────────────────────────────────────────────────────────────

    @Nested
    class PutTests {

        @Test
        void put_redisDisabled_noOp() {
            when(redisStore.isEnabled()).thenReturn(false);
            cache.put("merch-1", "key-1", response(), 3600L);
            verify(redisStore, never()).cacheResponse(any(), any(), any(), anyLong());
        }

        @Test
        void put_redisEnabled_cachesCorrectedEnvelope() {
            when(redisStore.isEnabled()).thenReturn(true);
            CachedIdempotencyResponse resp = response();

            cache.put("merch-1", "key-1", resp, 3600L);

            ArgumentCaptor<IdempotencyResponseEnvelope> envCap =
                    ArgumentCaptor.forClass(IdempotencyResponseEnvelope.class);
            verify(redisStore).cacheResponse(eq("merch-1"), eq("key-1"), envCap.capture(), eq(3600L));
            IdempotencyResponseEnvelope env = envCap.getValue();
            assertThat(env.requestHash()).isEqualTo("hash-1");
            assertThat(env.statusCode()).isEqualTo(200);
        }
    }

    // ── lock management ──────────────────────────────────────────────────────

    @Nested
    class LockTests {

        @Test
        void tryAcquireLock_delegatesToStore() {
            IdempotencyProcessingMarker marker =
                    new IdempotencyProcessingMarker("hash-1", "POST:/sub", "2026-01-01T00:00:00Z", "inst-1");
            when(redisStore.tryAcquireLock("merch-1", "key-1", marker)).thenReturn(true);

            assertThat(cache.tryAcquireLock("merch-1", "key-1", marker)).isTrue();
        }

        @Test
        void tryAcquireLock_lockAlreadyHeld_returnsFalse() {
            when(redisStore.tryAcquireLock(any(), any(), any())).thenReturn(false);

            assertThat(cache.tryAcquireLock("merch-1", "key-1",
                    new IdempotencyProcessingMarker("h", "e", "t", "i"))).isFalse();
        }

        @Test
        void releaseLock_delegatesToStore() {
            cache.releaseLock("merch-1", "key-1");
            verify(redisStore).releaseLock("merch-1", "key-1");
        }

        @Test
        void getProcessingMarker_delegatesToStore() {
            IdempotencyProcessingMarker marker =
                    new IdempotencyProcessingMarker("hash-1", "POST:/sub", "2026-01-01T00:00:00Z", "inst-1");
            when(redisStore.getProcessingMarker("merch-1", "key-1"))
                    .thenReturn(Optional.of(marker));

            Optional<IdempotencyProcessingMarker> result =
                    cache.getProcessingMarker("merch-1", "key-1");

            assertThat(result).isPresent().contains(marker);
        }

        @Test
        void getProcessingMarker_noLock_returnsEmpty() {
            when(redisStore.getProcessingMarker(any(), any())).thenReturn(Optional.empty());

            assertThat(cache.getProcessingMarker("merch-1", "key-1")).isEmpty();
        }
    }

    // ── fallback mode ─────────────────────────────────────────────────────────

    @Test
    void getFallbackMode_returnsConfiguredMode() {
        assertThat(cache.getFallbackMode())
                .isEqualTo(IdempotencyResponseCache.RedisFallbackMode.DEGRADE_TO_DB);
    }

    @Test
    void getFallbackMode_rejectMode_returnsReject() {
        ReflectionTestUtils.setField(cache, "fallbackMode",
                IdempotencyResponseCache.RedisFallbackMode.REJECT);
        assertThat(cache.getFallbackMode())
                .isEqualTo(IdempotencyResponseCache.RedisFallbackMode.REJECT);
    }
}
