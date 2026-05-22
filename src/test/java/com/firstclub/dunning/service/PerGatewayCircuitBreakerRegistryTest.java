package com.firstclub.dunning.service;

import com.firstclub.dunning.config.CircuitBreakerProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link PerGatewayCircuitBreakerRegistry}.
 *
 * <p>Core invariant: each gateway gets an independent circuit breaker — failures on
 * gateway A must not open the circuit breaker for gateway B.
 */
@DisplayName("PerGatewayCircuitBreakerRegistry — Unit Tests")
class PerGatewayCircuitBreakerRegistryTest {

    private SimpleMeterRegistry meterRegistry;
    private PerGatewayCircuitBreakerRegistry cbRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        cbRegistry = new PerGatewayCircuitBreakerRegistry(meterRegistry, new CircuitBreakerProperties());
    }

    @Nested
    @DisplayName("getOrCreate — lifecycle")
    class GetOrCreate {

        @Test
        @DisplayName("first access creates a new CB for the gateway")
        void getOrCreate_newGateway_returnsCb() {
            CircuitBreaker cb = cbRegistry.getOrCreate("stripe");
            assertThat(cb).isNotNull();
        }

        @Test
        @DisplayName("second access for same gateway returns the same instance")
        void getOrCreate_sameGateway_returnsSameInstance() {
            CircuitBreaker cb1 = cbRegistry.getOrCreate("stripe");
            CircuitBreaker cb2 = cbRegistry.getOrCreate("stripe");
            assertThat(cb1).isSameAs(cb2);
        }

        @Test
        @DisplayName("different gateway names produce distinct CB instances")
        void getOrCreate_differentGateways_returnsDifferentInstances() {
            CircuitBreaker cbStripe    = cbRegistry.getOrCreate("stripe");
            CircuitBreaker cbBraintree = cbRegistry.getOrCreate("braintree");
            assertThat(cbStripe).isNotSameAs(cbBraintree);
        }

        @Test
        @DisplayName("new CB starts in CLOSED state")
        void getOrCreate_newCb_isInitiallyClosed() {
            CircuitBreaker cb = cbRegistry.getOrCreate("adyen");
            assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("size increments for each unique gateway")
        void getOrCreate_multipleGateways_sizeReflectsCount() {
            cbRegistry.getOrCreate("stripe");
            cbRegistry.getOrCreate("braintree");
            cbRegistry.getOrCreate("adyen");
            assertThat(cbRegistry.size()).isEqualTo(3);
        }

        @Test
        @DisplayName("duplicate access does not increase size")
        void getOrCreate_duplicateAccess_doesNotIncreaseSize() {
            cbRegistry.getOrCreate("stripe");
            cbRegistry.getOrCreate("stripe");
            assertThat(cbRegistry.size()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("getState — state reporting")
    class GetState {

        @Test
        @DisplayName("returns CLOSED before any calls")
        void getState_unknownGateway_returnsClosed() {
            assertThat(cbRegistry.getState("unknown-gateway"))
                    .isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("reflects actual CB state after access")
        void getState_knownGateway_reflectsState() {
            cbRegistry.getOrCreate("stripe");
            assertThat(cbRegistry.getState("stripe")).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    @Nested
    @DisplayName("Gateway isolation — core invariant")
    class GatewayIsolation {

        @Test
        @DisplayName("opening CB for gateway A does not affect gateway B")
        void gatewayA_open_doesNotAffectGatewayB() {
            CircuitBreaker cbStripe    = cbRegistry.getOrCreate("stripe");
            CircuitBreaker cbBraintree = cbRegistry.getOrCreate("braintree");

            // Force stripe CB into OPEN by recording enough failures
            forceOpen(cbStripe);

            // Stripe CB is now OPEN
            assertThat(cbStripe.getState()).isEqualTo(CircuitBreaker.State.OPEN);
            // Braintree CB must remain CLOSED
            assertThat(cbBraintree.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        @DisplayName("stripe OPEN rejects new calls while braintree accepts them")
        void gatewayA_open_braintreeStillAcceptsCalls() {
            CircuitBreaker cbStripe    = cbRegistry.getOrCreate("stripe");
            CircuitBreaker cbBraintree = cbRegistry.getOrCreate("braintree");

            forceOpen(cbStripe);

            // Stripe calls should throw CallNotPermittedException
            assertThatThrownBy(() -> cbStripe.executeSupplier(() -> "stripe-call"))
                    .isInstanceOf(CallNotPermittedException.class);

            // Braintree calls should succeed
            String result = cbBraintree.executeSupplier(() -> "braintree-ok");
            assertThat(result).isEqualTo("braintree-ok");
        }

        @Test
        @DisplayName("three gateways: two OPEN, one CLOSED — each isolated")
        void threeGateways_twoOpen_oneClosedEachIsolated() {
            CircuitBreaker cbA = cbRegistry.getOrCreate("gateway-a");
            CircuitBreaker cbB = cbRegistry.getOrCreate("gateway-b");
            CircuitBreaker cbC = cbRegistry.getOrCreate("gateway-c");

            forceOpen(cbA);
            forceOpen(cbB);

            assertThat(cbA.getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(cbB.getState()).isEqualTo(CircuitBreaker.State.OPEN);
            assertThat(cbC.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    /**
     * Records enough failures to trip a newly built circuit breaker into OPEN state.
     * Uses CB transition to OPEN directly since the sliding window requires 5+ calls
     * and 50%+ failure rate.
     */
    private static void forceOpen(CircuitBreaker cb) {
        cb.transitionToOpenState();
    }
}
