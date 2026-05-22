package com.firstclub.platform.chaos;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests verifying the chaos scenario infrastructure is correctly defined.
 *
 * <p>These tests verify the contract of {@link ChaosScenario}, {@link ChaosScenarioResult},
 * and associated value objects — not live system behaviour.
 * Live chaos scenario execution is handled by integration tests in the chaos-test package.
 */
@DisplayName("Chaos Infrastructure — Unit Tests")
class ChaosScenarioTest {

    @Nested
    @DisplayName("ChaosScenario enum")
    class ChaosScenarioEnum {

        @Test
        @DisplayName("all 8 required scenarios are defined")
        void allEightScenariosPresent() {
            ChaosScenario[] scenarios = ChaosScenario.values();
            assertThat(scenarios).hasSize(8);
        }

        @Test
        @DisplayName("each scenario has non-blank domain, description, and expected behavior")
        void allScenariosFullyDocumented() {
            for (ChaosScenario s : ChaosScenario.values()) {
                assertThat(s.getDomain())
                    .as("%s.getDomain()", s)
                    .isNotBlank();
                assertThat(s.getDescription())
                    .as("%s.getDescription()", s)
                    .isNotBlank();
                assertThat(s.getExpectedBehavior())
                    .as("%s.getExpectedBehavior()", s)
                    .isNotBlank();
            }
        }

        @Test
        @DisplayName("all required domain categories are covered")
        void requiredDomainsAreCovered() {
            List<String> domains = java.util.Arrays.stream(ChaosScenario.values())
                    .map(ChaosScenario::getDomain)
                    .distinct()
                    .toList();
            assertThat(domains).contains("redis", "gateway", "outbox", "webhook", "database",
                    "dunning", "scheduler");
        }

        @Test
        @DisplayName("contains gateway timeout scenario")
        void containsGatewayTimeoutScenario() {
            assertThat(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT.getDomain()).isEqualTo("gateway");
        }

        @Test
        @DisplayName("contains concurrent dunning race scenario")
        void containsConcurrentDunningRace() {
            assertThat(ChaosScenario.CONCURRENT_DUNNING_RACE).isNotNull();
        }
    }

    @Nested
    @DisplayName("ChaosScenarioResult")
    class ResultTests {

        @Test
        @DisplayName("passed factory method creates result with passed=true and no violations")
        void passedFactory_setsPassedTrue() {
            Instant start = Instant.now().minusSeconds(5);
            Instant end   = Instant.now();
            ChaosScenarioResult result = ChaosScenarioResult.passed(
                ChaosScenario.REDIS_UNAVAILABLE, start, end,
                List.of("Redis dropped, rate limiting degraded gracefully"),
                java.time.Duration.ofSeconds(2));

            assertThat(result.passed()).isTrue();
            assertThat(result.hasFailed()).isFalse();
            assertThat(result.invariantViolations()).isEmpty();
            assertThat(result.observations()).hasSize(1);
        }

        @Test
        @DisplayName("failed factory method creates result with passed=false and violations")
        void failedFactory_setsPassedFalse() {
            Instant start = Instant.now().minusSeconds(10);
            Instant end   = Instant.now();
            ChaosScenarioResult result = ChaosScenarioResult.failed(
                ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT, start, end,
                List.of("All attempts timed out"),
                List.of("Duplicate charge detected for intent 42"));

            assertThat(result.passed()).isFalse();
            assertThat(result.hasFailed()).isTrue();
            assertThat(result.invariantViolations()).containsExactly(
                "Duplicate charge detected for intent 42");
        }

        @Test
        @DisplayName("totalDuration computes correct elapsed time")
        void totalDuration_computedCorrectly() {
            Instant start = Instant.parse("2026-05-22T10:00:00Z");
            Instant end   = Instant.parse("2026-05-22T10:00:45Z");
            ChaosScenarioResult result = ChaosScenarioResult.passed(
                ChaosScenario.OUTBOX_HANDLER_EXCEPTION, start, end,
                List.of(), java.time.Duration.ZERO);

            assertThat(result.totalDuration().toSeconds()).isEqualTo(45);
        }

        @Test
        @DisplayName("toMarkdownRow contains scenario name and status")
        void toMarkdownRow_containsKeyFields() {
            Instant now = Instant.now();
            ChaosScenarioResult passed = ChaosScenarioResult.passed(
                ChaosScenario.WEBHOOK_REPLAY, now, now,
                List.of(), java.time.Duration.ZERO);
            ChaosScenarioResult failed = ChaosScenarioResult.failed(
                ChaosScenario.DB_POOL_PRESSURE, now, now,
                List.of(), List.of("violation 1"));

            assertThat(passed.toMarkdownRow()).contains("WEBHOOK_REPLAY").contains("PASS");
            assertThat(failed.toMarkdownRow()).contains("DB_POOL_PRESSURE").contains("FAIL");
        }
    }

    @Nested
    @DisplayName("FailureScenario enum")
    class FailureScenarioEnum {

        @Test
        @DisplayName("all 7 failure scenarios are defined")
        void allSevenScenariosPresent() {
            assertThat(FailureScenario.values()).hasSize(7);
        }

        @Test
        @DisplayName("each failure scenario has domain and description")
        void allScenariosDocumented() {
            for (FailureScenario s : FailureScenario.values()) {
                assertThat(s.getDomain()).isNotBlank();
                assertThat(s.getDescription()).isNotBlank();
            }
        }

        @Test
        @DisplayName("gateway timeout has payments.gateway domain")
        void gatewayTimeoutDomain() {
            assertThat(FailureScenario.GATEWAY_TIMEOUT.getDomain()).isEqualTo("payments.gateway");
        }

        @Test
        @DisplayName("redis unavailable has redis domain")
        void redisUnavailableDomain() {
            assertThat(FailureScenario.REDIS_UNAVAILABLE.getDomain()).isEqualTo("redis");
        }
    }
}
