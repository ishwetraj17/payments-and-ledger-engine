package com.firstclub.dunning.service;

import com.firstclub.dunning.config.CircuitBreakerProperties;
import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeResult;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link GatewayFallbackRouter}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GatewayFallbackRouter — Unit Tests")
class GatewayFallbackRouterTest {

    @Mock private PaymentGatewayPort gatewayPort;

    private MeterRegistry meterRegistry;
    private PerGatewayCircuitBreakerRegistry cbRegistry;
    private GatewayFallbackRouter router;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        cbRegistry = new PerGatewayCircuitBreakerRegistry(
                (MeterRegistry) meterRegistry, new CircuitBreakerProperties());
        router = new GatewayFallbackRouter(gatewayPort, cbRegistry, meterRegistry);
        ReflectionTestUtils.setField(router, "primaryGatewayName", "primary-gw");
        ReflectionTestUtils.setField(router, "fallbackGatewayName", "fallback-gw");
        router.init();
    }

    @Nested
    @DisplayName("Primary gateway healthy — routes normally")
    class PrimaryHealthy {

        @Test
        @DisplayName("routes to primary when CB is CLOSED")
        void routesToPrimary_whenCbClosed() {
            when(gatewayPort.chargeWithCode(anyLong())).thenReturn(ChargeResult.success());

            ChargeResult result = router.chargeWithFallback(1L, "idem-key-1");

            assertThat(result.isSuccess()).isTrue();
            verify(gatewayPort, times(1)).chargeWithCode(1L);
        }

        @Test
        @DisplayName("returns FAILED from primary without falling back on gateway-level decline")
        void primaryGatewayDecline_doesNotFallback() {
            when(gatewayPort.chargeWithCode(anyLong())).thenReturn(ChargeResult.failed("card_declined"));

            ChargeResult result = router.chargeWithFallback(2L, "idem-key-2");

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.failureCode()).isEqualTo("card_declined");
            // Only one call — no fallback for gateway-level declines
            verify(gatewayPort, times(1)).chargeWithCode(2L);
        }

        @Test
        @DisplayName("isPrimaryHealthy returns true when CB is CLOSED")
        void isPrimaryHealthy_cbClosed_returnsTrue() {
            assertThat(router.isPrimaryHealthy()).isTrue();
        }
    }

    @Nested
    @DisplayName("Primary gateway OPEN — routes to fallback")
    class PrimaryOpen {

        @BeforeEach
        void openPrimary() {
            cbRegistry.getOrCreate("primary-gw").transitionToOpenState();
        }

        @Test
        @DisplayName("routes to fallback when primary CB is OPEN")
        void routesToFallback_whenPrimaryCbOpen() {
            when(gatewayPort.chargeWithCode(anyLong())).thenReturn(ChargeResult.success());

            ChargeResult result = router.chargeWithFallback(3L, "idem-key-3");

            assertThat(result.isSuccess()).isTrue();
            // Fallback gateway is also backed by the same port (simulated)
            verify(gatewayPort, times(1)).chargeWithCode(3L);
        }

        @Test
        @DisplayName("fallback counter increments when primary CB is OPEN")
        void fallbackCounter_incrementsWhenPrimaryOpen() {
            when(gatewayPort.chargeWithCode(anyLong())).thenReturn(ChargeResult.success());

            router.chargeWithFallback(4L, "idem-key-4");

            double count = meterRegistry.find(GatewayFallbackRouter.METRIC_FALLBACK)
                    .tag("reason", "cb_open").counter().count();
            assertThat(count).isEqualTo(1.0);
        }

        @Test
        @DisplayName("isPrimaryHealthy returns false when CB is OPEN")
        void isPrimaryHealthy_cbOpen_returnsFalse() {
            assertThat(router.isPrimaryHealthy()).isFalse();
        }

        @Test
        @DisplayName("primaryGatewayState returns OPEN")
        void primaryGatewayState_returnsOpen() {
            assertThat(router.primaryGatewayState()).isEqualTo(CircuitBreaker.State.OPEN);
        }
    }

    @Nested
    @DisplayName("Primary gateway exception — routes to fallback")
    class PrimaryException {

        @Test
        @DisplayName("routes to fallback and increments exception counter on primary exception")
        void routesToFallback_onPrimaryException() {
            // First call (primary via CB) throws; second call (fallback via CB) succeeds
            when(gatewayPort.chargeWithCode(anyLong()))
                    .thenThrow(new RuntimeException("primary down"))
                    .thenReturn(ChargeResult.success());

            ChargeResult result = router.chargeWithFallback(5L, "idem-key-5");

            assertThat(result.isSuccess()).isTrue();
            verify(gatewayPort, times(2)).chargeWithCode(5L);

            double count = meterRegistry.find(GatewayFallbackRouter.METRIC_FALLBACK)
                    .tag("reason", "primary_exception").counter().count();
            assertThat(count).isEqualTo(1.0);
        }

        @Test
        @DisplayName("returns fallback_gateway_failed if fallback also throws")
        void bothFail_returnsFallbackGatewayFailed() {
            when(gatewayPort.chargeWithCode(anyLong()))
                    .thenThrow(new RuntimeException("primary down"))
                    .thenThrow(new RuntimeException("fallback down"));

            ChargeResult result = router.chargeWithFallback(6L, "idem-key-6");

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.failureCode()).isEqualTo("fallback_gateway_failed");
        }
    }

    @Nested
    @DisplayName("Metrics — counters start at zero")
    class MetricInitialization {

        @Test
        @DisplayName("fallback counter starts at zero for all reasons")
        void fallbackCounters_startAtZero() {
            double cbOpenCount = meterRegistry.find(GatewayFallbackRouter.METRIC_FALLBACK)
                    .tag("reason", "cb_open").counter().count();
            double exceptionCount = meterRegistry.find(GatewayFallbackRouter.METRIC_FALLBACK)
                    .tag("reason", "primary_exception").counter().count();

            assertThat(cbOpenCount).isZero();
            assertThat(exceptionCount).isZero();
        }
    }
}
