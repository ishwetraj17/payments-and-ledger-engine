package com.shwetraj.membership.ratelimit;

import com.shwetraj.platform.ratelimit.RateLimitDecision;
import com.shwetraj.platform.ratelimit.RateLimitPolicy;
import com.shwetraj.platform.ratelimit.RateLimitProperties;
import com.shwetraj.platform.ratelimit.RedisSlidingWindowRateLimiter;
import com.shwetraj.platform.ratelimit.RateLimitEventRepository;
import com.shwetraj.platform.redis.RedisAvailabilityService;
import com.shwetraj.platform.redis.RedisKeyFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RedisSlidingWindowRateLimiter}.
 *
 * <p>All interactions with {@link StringRedisTemplate} and the DB are mocked so
 * that tests run without a real Redis or PostgreSQL instance.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RedisSlidingWindowRateLimiter tests")
class RedisSlidingWindowRateLimiterTest {

    @Mock private ObjectProvider<StringRedisTemplate> templateProvider;
    @Mock private StringRedisTemplate                  redisTemplate;
    @Mock private RedisKeyFactory                      keyFactory;
    @Mock private RateLimitProperties                  properties;
    @Mock private RedisAvailabilityService             availabilityService;
    @Mock private RateLimitEventRepository             eventRepository;

    private RedisSlidingWindowRateLimiter rateLimiter;

    @BeforeEach
    void setUp() {
        lenient().when(properties.resolveLimit(any())).thenAnswer(inv ->
                ((RateLimitPolicy) inv.getArgument(0)).getDefaultLimit());
        lenient().when(properties.resolveWindow(any())).thenAnswer(inv ->
                ((RateLimitPolicy) inv.getArgument(0)).getDefaultWindow());
        lenient().when(properties.isEnabled()).thenReturn(true);

        lenient().when(keyFactory.rateLimitAuthIpKey(anyString()))
                .thenReturn("dev:payments-ledger:rl:auth:ip:127.0.0.1");
        lenient().when(keyFactory.rateLimitAuthEmailKey(anyString()))
                .thenReturn("dev:payments-ledger:rl:auth:user:test@example.com");
        lenient().when(keyFactory.rateLimitPayConfirmKey(anyString(), anyString()))
                .thenReturn("dev:payments-ledger:rl:payconfirm:10:cust-1");
        lenient().when(keyFactory.rateLimitWebhookKey(anyString(), anyString()))
                .thenReturn("dev:payments-ledger:rl:webhook:gateway:127.0.0.1");
        lenient().when(keyFactory.rateLimitApiKeyKey(anyString(), anyString()))
                .thenReturn("dev:payments-ledger:rl:apikey:10:abcd1234");

        rateLimiter = new RedisSlidingWindowRateLimiter(
                templateProvider, keyFactory, availabilityService, properties, eventRepository);
    }

    // ── Redis disabled / unavailable ──────────────────────────────────────────

    @Nested
    @DisplayName("When Redis is unavailable")
    class RedisUnavailableTests {

        @BeforeEach
        void disableRedis() {
            when(availabilityService.isAvailable()).thenReturn(false);
        }

        @Test
        @DisplayName("checkLimit returns permissive decision without touching Redis")
        void checkLimit_redisDown_returnsPermissive() {
            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.AUTH_BY_IP, "127.0.0.1");

            assertThat(decision.allowed()).isTrue();
            // permissive() returns limit - 1 as remaining
            assertThat(decision.remaining()).isEqualTo(
                    RateLimitPolicy.AUTH_BY_IP.getDefaultLimit() - 1);
            verify(templateProvider, never()).getIfAvailable();
        }

        @Test
        @DisplayName("isEnabled returns false when Redis is unavailable")
        void isEnabled_returnsTrue() {
            assertThat(rateLimiter.isEnabled()).isFalse();
        }
    }

    // ── Rate limit disabled via configuration ─────────────────────────────────

    @Nested
    @DisplayName("When rate limiting is disabled via config")
    class RateLimitDisabledTests {

        @BeforeEach
        void disableRateLimit() {
            when(properties.isEnabled()).thenReturn(false);
            lenient().when(availabilityService.isAvailable()).thenReturn(true);
        }

        @Test
        @DisplayName("checkLimit returns permissive decision immediately")
        void checkLimit_disabled_returnsPermissive() {
            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.APIKEY_GENERAL, "merchant-1", "abcd1234");

            assertThat(decision.allowed()).isTrue();
            // Disabled path re-uses permissive() which returns defaultLimit - 1
            assertThat(decision.remaining()).isEqualTo(
                    RateLimitPolicy.APIKEY_GENERAL.getDefaultLimit() - 1);
        }

        @Test
        @DisplayName("isEnabled returns false")
        void isEnabled_returnsFalse() {
            assertThat(rateLimiter.isEnabled()).isFalse();
        }
    }

    // ── Lua script result handling ─────────────────────────────────────────────

    @Nested
    @DisplayName("When Redis is available")
    class RedisAvailableTests {

        @BeforeEach
        void enableRedis() {
            lenient().when(availabilityService.isAvailable()).thenReturn(true);
            lenient().when(templateProvider.getIfAvailable()).thenReturn(redisTemplate);
        }

        @Test
        @DisplayName("checkLimit allows the request when Lua script returns 1")
        void checkLimit_luaAllows_returnsPermit() {
            // Lua returns [allowed=1, remaining=19, resetMs=epochMs]
            long resetMs = System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
            when(redisTemplate.execute(
                    any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(1L, 19L, resetMs));

            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.AUTH_BY_IP, "127.0.0.1");

            assertThat(decision.allowed()).isTrue();
            assertThat(decision.remaining()).isEqualTo(19);
            assertThat(decision.limit()).isEqualTo(RateLimitPolicy.AUTH_BY_IP.getDefaultLimit());
        }

        @Test
        @DisplayName("checkLimit denies the request when Lua script returns 0")
        void checkLimit_luaDenies_returnsDeny() {
            long resetMs = System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
            when(redisTemplate.execute(
                    any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(0L, 0L, resetMs));

            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.AUTH_BY_IP, "127.0.0.1");

            assertThat(decision.allowed()).isFalse();
            assertThat(decision.remaining()).isZero();
        }

        @Test
        @DisplayName("checkLimit falls back to permissive when Lua throws")
        void checkLimit_luaException_returnsPermissive() {
            when(redisTemplate.execute(
                    any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenThrow(new RuntimeException("Redis connection reset"));

            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.AUTH_BY_IP, "127.0.0.1");

            assertThat(decision.allowed()).isTrue();
            // permissive() returns limit - 1 as remaining
            assertThat(decision.remaining()).isEqualTo(
                    RateLimitPolicy.AUTH_BY_IP.getDefaultLimit() - 1);
        }

        @Test
        @DisplayName("PAYMENT_CONFIRM policy uses two-subject key")
        void checkLimit_paymentConfirm_usesTwoSubjects() {
            long resetMs = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
            when(redisTemplate.execute(
                    any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(1L, 9L, resetMs));

            RateLimitDecision decision = rateLimiter.checkLimit(
                    RateLimitPolicy.PAYMENT_CONFIRM, "merchant-10", "cust-1");

            assertThat(decision.allowed()).isTrue();
            assertThat(decision.policy()).isEqualTo(RateLimitPolicy.PAYMENT_CONFIRM);
            verify(keyFactory).rateLimitPayConfirmKey("merchant-10", "cust-1");
        }

        @Test
        @DisplayName("Block event is persisted when Lua denies")
        void checkLimit_denied_persistsAuditRecord() {
            long resetMs = System.currentTimeMillis() + Duration.ofSeconds(60).toMillis();
            when(redisTemplate.execute(
                    any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(0L, 0L, resetMs));

            rateLimiter.checkLimit(RateLimitPolicy.WEBHOOK_INGEST, "gateway", "10.0.0.1");

            verify(eventRepository, timeout(200)).save(argThat(e ->
                    e.getCategory().equals("WEBHOOK_INGEST") && e.isBlocked()));
        }

        @Test
        @DisplayName("getBlocksLastHour delegates to repository")
        void getBlocksLastHour_delegatesToRepository() {
            when(eventRepository.countBlocksLastHour()).thenReturn(7L);
            assertThat(rateLimiter.getBlocksLastHour()).isEqualTo(7L);
        }

        @Test
        @DisplayName("totalBlockCount increments on each deny")
        void totalBlockCount_incrementsPerDeny() {
            long resetMs = System.currentTimeMillis() + 60_000L;
            when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(0L, 0L, resetMs));

            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");

            assertThat(rateLimiter.getTotalBlockCount()).isEqualTo(3L);
        }

        @Test
        @DisplayName("getBlocksLastHour falls back to totalBlockCount when repository throws")
        void getBlocksLastHour_repositoryThrows_fallsBackToTotalBlockCount() {
            long resetMs = System.currentTimeMillis() + 60_000L;
            when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(0L, 0L, resetMs));
            when(eventRepository.countBlocksLastHour()).thenThrow(new RuntimeException("DB error"));

            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");

            assertThat(rateLimiter.getBlocksLastHour()).isEqualTo(2L);
        }

        @Test
        @DisplayName("Null Lua result → permissive response")
        void checkLimit_nullLuaResult_returnsPermissive() {
            when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(null);

            RateLimitDecision decision = rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");

            assertThat(decision.allowed()).isTrue();
        }

        @Test
        @DisplayName("Null RedisTemplate → permissive response")
        void checkLimit_nullTemplate_returnsPermissive() {
            when(templateProvider.getIfAvailable()).thenReturn(null);

            RateLimitDecision decision = rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "10.0.0.1");

            assertThat(decision.allowed()).isTrue();
        }
    }

    // ── Key factory routing (tested via checkLimit) ───────────────────────────

    @Nested
    @DisplayName("Key factory routing for all policies")
    class KeyRoutingTests {

        @BeforeEach
        void enableRedis() {
            when(availabilityService.isAvailable()).thenReturn(true);
            when(templateProvider.getIfAvailable()).thenReturn(redisTemplate);
            long resetMs = System.currentTimeMillis() + 60_000L;
            lenient().when(redisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                    .thenReturn(java.util.List.of(1L, 9L, resetMs));
        }

        @Test
        void checkLimit_authByIp_usesIpKeyFactory() {
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP, "192.168.1.1");
            verify(keyFactory).rateLimitAuthIpKey("192.168.1.1");
        }

        @Test
        void checkLimit_authByEmail_usesEmailKeyFactory() {
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_EMAIL, "user@test.com");
            verify(keyFactory).rateLimitAuthEmailKey("user@test.com");
        }

        @Test
        void checkLimit_webhookIngest_usesWebhookKeyFactory() {
            rateLimiter.checkLimit(RateLimitPolicy.WEBHOOK_INGEST, "gateway", "1.2.3.4");
            verify(keyFactory).rateLimitWebhookKey("gateway", "1.2.3.4");
        }

        @Test
        void checkLimit_apiKeyGeneral_usesApiKeyKeyFactory() {
            rateLimiter.checkLimit(RateLimitPolicy.APIKEY_GENERAL, "merch-1", "key-abc");
            verify(keyFactory).rateLimitApiKeyKey("merch-1", "key-abc");
        }

        @Test
        void checkLimit_missingSubject_usesUnknownFallback() {
            rateLimiter.checkLimit(RateLimitPolicy.AUTH_BY_IP);
            verify(keyFactory).rateLimitAuthIpKey("unknown");
        }
    }
}
