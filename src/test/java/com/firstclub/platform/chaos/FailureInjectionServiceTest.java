package com.firstclub.platform.chaos;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link FailureInjectionService}.
 */
@DisplayName("FailureInjectionService — Unit Tests")
class FailureInjectionServiceTest {

    private FailureInjectionProperties props;
    private FailureInjectionService service;

    @BeforeEach
    void setUp() {
        props = new FailureInjectionProperties();
        service = new FailureInjectionService(props, new SimpleMeterRegistry());
        service.init();
    }

    @Nested
    @DisplayName("Master switch")
    class MasterSwitch {

        @Test
        @DisplayName("returns false for all scenarios when master switch is disabled")
        void masterSwitchDisabled_neverInjects() {
            props.setEnabled(false);
            props.setGatewayTimeoutRatePct(100);
            props.setGatewayFailureRatePct(100);

            for (FailureScenario s : FailureScenario.values()) {
                assertThat(service.shouldInject(s))
                    .as("scenario " + s + " should not inject when disabled")
                    .isFalse();
            }
        }

        @Test
        @DisplayName("returns correct state from isEnabled()")
        void isEnabled_reflectsProperty() {
            props.setEnabled(false);
            assertThat(service.isEnabled()).isFalse();
            props.setEnabled(true);
            assertThat(service.isEnabled()).isTrue();
        }
    }

    @Nested
    @DisplayName("Probabilistic injection")
    class Probabilistic {

        @Test
        @DisplayName("0% rate never injects even when enabled")
        void zeroRate_neverInjects() {
            props.setEnabled(true);
            props.setGatewayTimeoutRatePct(0);

            long injectCount = java.util.stream.IntStream.range(0, 200)
                .filter(i -> service.shouldInject(FailureScenario.GATEWAY_TIMEOUT))
                .count();

            assertThat(injectCount).isZero();
        }

        @Test
        @DisplayName("100% rate always injects when enabled")
        void hundredPercentRate_alwaysInjects() {
            props.setEnabled(true);
            props.setGatewayTimeoutRatePct(100);

            long injectCount = java.util.stream.IntStream.range(0, 20)
                .filter(i -> service.shouldInject(FailureScenario.GATEWAY_TIMEOUT))
                .count();

            assertThat(injectCount).isEqualTo(20);
        }
    }

    @Nested
    @DisplayName("Forced overrides")
    class ForcedOverrides {

        @BeforeEach
        void enableService() {
            props.setEnabled(true);
        }

        @Test
        @DisplayName("forceActivate overrides zero rate")
        void forceActivate_overridesZeroRate() {
            props.setGatewayFailureRatePct(0);
            service.forceActivate(FailureScenario.GATEWAY_FAILURE);

            assertThat(service.shouldInject(FailureScenario.GATEWAY_FAILURE)).isTrue();
        }

        @Test
        @DisplayName("forceDeactivate overrides 100% rate")
        void forceDeactivate_overridesHundredPercentRate() {
            props.setGatewayTimeoutRatePct(100);
            service.forceDeactivate(FailureScenario.GATEWAY_TIMEOUT);

            assertThat(service.shouldInject(FailureScenario.GATEWAY_TIMEOUT)).isFalse();
        }

        @Test
        @DisplayName("clearForces reverts to probabilistic mode")
        void clearForces_revertsToZeroRate() {
            props.setGatewayTimeoutRatePct(0);
            service.forceActivate(FailureScenario.GATEWAY_TIMEOUT);
            service.clearForces();

            assertThat(service.shouldInject(FailureScenario.GATEWAY_TIMEOUT)).isFalse();
        }

        @Test
        @DisplayName("forceActivate then forceDeactivate — deactivate wins")
        void activateThenDeactivate_deactivateWins() {
            service.forceActivate(FailureScenario.OUTBOX_HANDLER_FAILURE);
            service.forceDeactivate(FailureScenario.OUTBOX_HANDLER_FAILURE);

            assertThat(service.shouldInject(FailureScenario.OUTBOX_HANDLER_FAILURE)).isFalse();
        }
    }

    @Nested
    @DisplayName("Latency injection")
    class LatencyInjection {

        @Test
        @DisplayName("returns 0 latency when not enabled")
        void returnsZeroWhenDisabled() {
            props.setEnabled(false);
            props.setGatewayLatencyMs(500);
            assertThat(service.getGatewayLatencyMs()).isZero();
        }

        @Test
        @DisplayName("returns configured latency when enabled")
        void returnsLatencyWhenEnabled() {
            props.setEnabled(true);
            props.setGatewayLatencyMs(250);
            assertThat(service.getGatewayLatencyMs()).isEqualTo(250);
        }
    }

    @Nested
    @DisplayName("Status report")
    class StatusReport {

        @Test
        @DisplayName("getStatus returns enabled flag and configured rates")
        void getStatus_containsExpectedKeys() {
            props.setEnabled(true);
            props.setGatewayTimeoutRatePct(15);
            service.forceActivate(FailureScenario.REDIS_UNAVAILABLE);

            var status = service.getStatus();

            assertThat(status).containsKey("enabled");
            assertThat(status).containsKey("forcedActive");
            assertThat(status).containsKey("forcedInactive");
            assertThat(status).containsKey("configuredRates");
            assertThat(status.get("enabled")).isEqualTo(true);

            @SuppressWarnings("unchecked")
            java.util.List<String> active = (java.util.List<String>) status.get("forcedActive");
            assertThat(active).contains("REDIS_UNAVAILABLE");
        }
    }

    @Nested
    @DisplayName("Metrics registration")
    class MetricsRegistration {

        @Test
        @DisplayName("activation counter increments on injection")
        void activationCounter_incrementsOnInjection() {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            FailureInjectionService svc = new FailureInjectionService(props, registry);
            svc.init();
            props.setEnabled(true);

            svc.forceActivate(FailureScenario.GATEWAY_FAILURE);
            svc.shouldInject(FailureScenario.GATEWAY_FAILURE);
            svc.shouldInject(FailureScenario.GATEWAY_FAILURE);

            double count = registry.counter(FailureInjectionService.METRIC_ACTIVATIONS,
                "scenario", "gateway_failure", "domain", "payments.gateway").count();
            assertThat(count).isEqualTo(2.0);
        }
    }
}
