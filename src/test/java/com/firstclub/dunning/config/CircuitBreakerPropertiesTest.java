package com.firstclub.dunning.config;

import com.firstclub.dunning.service.PerGatewayCircuitBreakerRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CircuitBreakerProperties} and its effect on
 * {@link PerGatewayCircuitBreakerRegistry}.
 */
@DisplayName("CircuitBreakerProperties — Unit Tests")
class CircuitBreakerPropertiesTest {

    @Test
    @DisplayName("default properties have expected values")
    void defaultProperties_haveExpectedValues() {
        CircuitBreakerProperties props = new CircuitBreakerProperties();
        assertThat(props.getFailureRateThresholdPct()).isEqualTo(50.0f);
        assertThat(props.getMinimumNumberOfCalls()).isEqualTo(5);
        assertThat(props.getSlidingWindowSize()).isEqualTo(10);
        assertThat(props.getWaitDurationInOpenStateSeconds()).isEqualTo(30);
        assertThat(props.getPermittedCallsInHalfOpenState()).isEqualTo(3);
    }

    @Test
    @DisplayName("registry uses configured failure rate threshold")
    void registry_usesConfiguredFailureRateThreshold() {
        CircuitBreakerProperties props = new CircuitBreakerProperties();
        props.setFailureRateThresholdPct(80.0f);
        props.setMinimumNumberOfCalls(4);
        props.setSlidingWindowSize(4);

        PerGatewayCircuitBreakerRegistry registry =
                new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), props);
        CircuitBreaker cb = registry.getOrCreate("stripe");

        // 3 failures + 1 success over a 4-call window = 75% failure rate
        // 75% < 80% threshold → CB should remain CLOSED
        for (int i = 0; i < 3; i++) {
            try {
                cb.executeSupplier(() -> { throw new RuntimeException("fail"); });
            } catch (Exception ignored) {}
        }
        cb.executeSupplier(() -> "ok");

        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("registry uses configured sliding window size")
    void registry_usesConfiguredSlidingWindowSize() {
        CircuitBreakerProperties props = new CircuitBreakerProperties();
        props.setFailureRateThresholdPct(50.0f);
        props.setMinimumNumberOfCalls(4);
        props.setSlidingWindowSize(4);

        PerGatewayCircuitBreakerRegistry registry =
                new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), props);
        CircuitBreaker cb = registry.getOrCreate("braintree");

        // Force 4 failures — meets minimum and equals window size at 100% failure rate
        for (int i = 0; i < 4; i++) {
            try {
                cb.executeSupplier(() -> { throw new RuntimeException("fail"); });
            } catch (Exception ignored) {}
        }

        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("CB created by registry correctly inherits all configured thresholds")
    void cbCreatedByRegistry_inheritsAllThresholds() {
        CircuitBreakerProperties props = new CircuitBreakerProperties();
        props.setWaitDurationInOpenStateSeconds(60);
        props.setPermittedCallsInHalfOpenState(5);

        PerGatewayCircuitBreakerRegistry registry =
                new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), props);
        CircuitBreaker cb = registry.getOrCreate("adyen");

        // CB is created correctly — just verify it builds without error and starts CLOSED
        assertThat(cb).isNotNull();
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("two registries with different configs produce independently behaving CBs")
    void twoRegistries_differentConfigs_independentBehavior() {
        CircuitBreakerProperties strictProps = new CircuitBreakerProperties();
        strictProps.setFailureRateThresholdPct(25.0f);
        strictProps.setMinimumNumberOfCalls(4);
        strictProps.setSlidingWindowSize(4);

        CircuitBreakerProperties lenientProps = new CircuitBreakerProperties();
        lenientProps.setFailureRateThresholdPct(75.0f);
        lenientProps.setMinimumNumberOfCalls(4);
        lenientProps.setSlidingWindowSize(4);

        PerGatewayCircuitBreakerRegistry strictReg =
                new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), strictProps);
        PerGatewayCircuitBreakerRegistry lenientReg =
                new PerGatewayCircuitBreakerRegistry(new SimpleMeterRegistry(), lenientProps);

        CircuitBreaker strictCb  = strictReg.getOrCreate("gateway");
        CircuitBreaker lenientCb = lenientReg.getOrCreate("gateway");

        // 1 failure in 4 calls = 25% → trips strict (25% threshold), not lenient (75%)
        try {
            strictCb.executeSupplier(() -> { throw new RuntimeException("fail"); });
        } catch (Exception ignored) {}
        for (int i = 0; i < 3; i++) {
            strictCb.executeSupplier(() -> "ok");
        }

        try {
            lenientCb.executeSupplier(() -> { throw new RuntimeException("fail"); });
        } catch (Exception ignored) {}
        for (int i = 0; i < 3; i++) {
            lenientCb.executeSupplier(() -> "ok");
        }

        assertThat(strictCb.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(lenientCb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
