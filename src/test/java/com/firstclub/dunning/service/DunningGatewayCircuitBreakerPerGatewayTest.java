package com.firstclub.dunning.service;

import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link DunningGatewayCircuitBreaker} per-gateway isolation behaviour
 * introduced in Phase 1.2.
 *
 * <p>Core invariant: opening the circuit breaker for gateway A must have zero
 * effect on gateway B's ability to process calls.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("DunningGatewayCircuitBreaker — Per-gateway isolation")
class DunningGatewayCircuitBreakerPerGatewayTest {

    @Mock private PaymentGatewayPort paymentGatewayPort;

    private PerGatewayCircuitBreakerRegistry registry;
    private DunningGatewayCircuitBreaker cb;

    @BeforeEach
    void setUp() {
        registry = new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), new com.firstclub.dunning.config.CircuitBreakerProperties());
        cb = new DunningGatewayCircuitBreaker(paymentGatewayPort, registry);
        when(paymentGatewayPort.charge(anyLong(), any())).thenReturn(ChargeOutcome.SUCCESS);
    }

    @Nested
    @DisplayName("charge with explicit gateway name")
    class ChargeWithGatewayName {

        @Test
        @DisplayName("routes call through named gateway CB")
        void charge_namedGateway_callsGatewayPort() {
            ChargeOutcome outcome = cb.charge(1L, "key-1", "stripe");
            assertThat(outcome).isEqualTo(ChargeOutcome.SUCCESS);
        }

        @Test
        @DisplayName("two different gateways use separate CBs")
        void charge_differentGateways_usesSeparateCbs() {
            cb.charge(1L, "key-1", "stripe");
            cb.charge(2L, "key-2", "braintree");

            assertThat(registry.size()).isEqualTo(2);
        }

        @Test
        @DisplayName("same gateway name on repeated calls reuses same CB")
        void charge_sameGateway_reusesCb() {
            cb.charge(1L, "key-1", "adyen");
            cb.charge(2L, "key-2", "adyen");

            assertThat(registry.size()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("backward-compatible overload")
    class BackwardCompatOverload {

        @Test
        @DisplayName("two-arg charge uses DEFAULT gateway name")
        void charge_twoArgs_usesDefaultGateway() {
            cb.charge(1L, "key-1");
            assertThat(registry.size()).isEqualTo(1);
            assertThat(registry.getState(DunningGatewayCircuitBreaker.DEFAULT_GATEWAY))
                    .isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    @Nested
    @DisplayName("Isolation — open CB for one gateway leaves other unaffected")
    class IsolationTest {

        @Test
        @DisplayName("opening stripe CB does not affect braintree CB")
        void stripeOpen_doesNotAffectBraintree() {
            // Create both CBs
            cb.charge(1L, "k1", "stripe");
            cb.charge(2L, "k2", "braintree");

            // Force stripe OPEN
            registry.getOrCreate("stripe").transitionToOpenState();

            // Stripe calls rejected
            assertThatThrownBy(() -> cb.charge(3L, "k3", "stripe"))
                    .isInstanceOf(CallNotPermittedException.class);

            // Braintree calls still succeed
            assertThat(cb.charge(4L, "k4", "braintree")).isEqualTo(ChargeOutcome.SUCCESS);
        }

        @Test
        @DisplayName("getState returns gateway-specific state")
        void getState_returnsGatewaySpecificState() {
            registry.getOrCreate("stripe").transitionToOpenState();
            registry.getOrCreate("braintree"); // just create in CLOSED

            assertThat(cb.getState("stripe")).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(cb.getState("braintree")).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("getState for unknown gateway returns CLOSED")
        void getState_unknownGateway_returnsClosed() {
            assertThat(cb.getState("unknown")).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }
}
