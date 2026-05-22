package com.firstclub.platform.chaos;

import com.firstclub.payments.entity.PaymentAttemptStatus;
import com.firstclub.payments.repository.PaymentAttemptRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChaosScenarioRunner — Unit Tests")
class ChaosScenarioRunnerTest {

    @Mock
    private FailureInjectionService failureInjectionService;

    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;

    private SimpleMeterRegistry meterRegistry;
    private ChaosScenarioRunner runner;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        runner = new ChaosScenarioRunner(failureInjectionService, paymentAttemptRepository, meterRegistry);
        runner.init();

        // Default: no violations — lenient so tests that don't call run() don't fail on unused stubs
        lenient().when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                .thenReturn(List.of());
        lenient().when(paymentAttemptRepository.countByStatus(PaymentAttemptStatus.UNKNOWN))
                .thenReturn(0L);
    }

    @Nested
    @DisplayName("run() — passed scenarios")
    class PassedScenarios {

        @Test
        @DisplayName("returns passed result when no invariant violations")
        void passesWithNoViolations() {
            ChaosScenarioResult result = runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            assertThat(result.passed()).isTrue();
            assertThat(result.hasFailed()).isFalse();
            assertThat(result.invariantViolations()).isEmpty();
        }

        @Test
        @DisplayName("observations include activation and deactivation messages")
        void observationsRecordInjectionLifecycle() {
            ChaosScenarioResult result = runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            assertThat(result.observations()).anyMatch(o -> o.contains("Activated"));
            assertThat(result.observations()).anyMatch(o -> o.contains("Deactivated"));
        }

        @Test
        @DisplayName("result contains the requested scenario")
        void resultContainsScenario() {
            ChaosScenarioResult result = runner.run(ChaosScenario.OUTBOX_HANDLER_EXCEPTION);

            assertThat(result.scenario()).isEqualTo(ChaosScenario.OUTBOX_HANDLER_EXCEPTION);
        }

        @Test
        @DisplayName("total duration is non-negative")
        void totalDurationIsNonNegative() {
            ChaosScenarioResult result = runner.run(ChaosScenario.WEBHOOK_REPLAY);

            assertThat(result.totalDuration().toMillis()).isGreaterThanOrEqualTo(0);
        }
    }

    @Nested
    @DisplayName("run() — failed scenarios (invariant violations)")
    class FailedScenarios {

        @Test
        @DisplayName("returns failed result when duplicate charges detected")
        void failsOnDuplicateCharges() {
            when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                    .thenReturn(Collections.singletonList(new Object[]{1L, 2L}));

            ChaosScenarioResult result = runner.run(ChaosScenario.GATEWAY_50_PERCENT_FAILURE);

            assertThat(result.passed()).isFalse();
            assertThat(result.invariantViolations()).hasSize(1);
            assertThat(result.invariantViolations().get(0)).contains("DUPLICATE_CHARGE");
        }

        @Test
        @DisplayName("invariant violation message includes duplicate count")
        void violationMessageIncludesCount() {
            when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                    .thenReturn(java.util.Arrays.asList(new Object[]{10L, 3L}, new Object[]{20L, 2L}));

            ChaosScenarioResult result = runner.run(ChaosScenario.GATEWAY_50_PERCENT_FAILURE);

            assertThat(result.invariantViolations().get(0)).contains("2");
        }
    }

    @Nested
    @DisplayName("Failure injection lifecycle")
    class InjectionLifecycle {

        @Test
        @DisplayName("activates injection before validation for mapped scenarios")
        void activatesInjectionBeforeValidation() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            verify(failureInjectionService).forceActivate(FailureScenario.GATEWAY_TIMEOUT);
        }

        @Test
        @DisplayName("deactivates injection after validation completes")
        void deactivatesInjectionAfterValidation() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            verify(failureInjectionService).forceDeactivate(FailureScenario.GATEWAY_TIMEOUT);
        }

        @Test
        @DisplayName("deactivates injection even when invariant violation occurs")
        void deactivatesEvenOnViolation() {
            when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                    .thenReturn(Collections.singletonList(new Object[]{1L, 2L}));

            runner.run(ChaosScenario.GATEWAY_50_PERCENT_FAILURE);

            verify(failureInjectionService).forceDeactivate(FailureScenario.GATEWAY_FAILURE);
        }

        @Test
        @DisplayName("does not call forceActivate for scenarios without direct injection mapping")
        void noActivationForConcurrencyScenarios() {
            runner.run(ChaosScenario.CONCURRENT_DUNNING_RACE);

            verify(failureInjectionService, never()).forceActivate(any());
            verify(failureInjectionService, never()).forceDeactivate(any());
        }

        @Test
        @DisplayName("SCHEDULER_STARVATION runs without injection activation")
        void schedulerStarvationNoInjection() {
            ChaosScenarioResult result = runner.run(ChaosScenario.SCHEDULER_STARVATION);

            assertThat(result.passed()).isTrue();
            verify(failureInjectionService, never()).forceActivate(any());
        }
    }

    @Nested
    @DisplayName("Scenario → FailureScenario mapping")
    class ScenarioMapping {

        @Test
        @DisplayName("OUTBOX_HANDLER_EXCEPTION maps to OUTBOX_HANDLER_FAILURE injection")
        void outboxHandlerMapping() {
            runner.run(ChaosScenario.OUTBOX_HANDLER_EXCEPTION);
            verify(failureInjectionService).forceActivate(FailureScenario.OUTBOX_HANDLER_FAILURE);
        }

        @Test
        @DisplayName("WEBHOOK_REPLAY maps to WEBHOOK_INVALID_SIGNATURE injection")
        void webhookReplayMapping() {
            runner.run(ChaosScenario.WEBHOOK_REPLAY);
            verify(failureInjectionService).forceActivate(FailureScenario.WEBHOOK_INVALID_SIGNATURE);
        }

        @Test
        @DisplayName("REDIS_UNAVAILABLE maps to REDIS_UNAVAILABLE injection")
        void redisMapping() {
            runner.run(ChaosScenario.REDIS_UNAVAILABLE);
            verify(failureInjectionService).forceActivate(FailureScenario.REDIS_UNAVAILABLE);
        }

        @Test
        @DisplayName("DB_POOL_PRESSURE maps to DB_POOL_PRESSURE injection")
        void dbPoolPressureMapping() {
            runner.run(ChaosScenario.DB_POOL_PRESSURE);
            verify(failureInjectionService).forceActivate(FailureScenario.DB_POOL_PRESSURE);
        }
    }

    @Nested
    @DisplayName("runAll()")
    class RunAll {

        @Test
        @DisplayName("returns one result per defined scenario")
        void returnsResultPerScenario() {
            List<ChaosScenarioResult> results = runner.runAll();

            assertThat(results).hasSize(ChaosScenario.values().length);
        }

        @Test
        @DisplayName("all results are non-null")
        void allResultsNonNull() {
            runner.runAll().forEach(r -> assertThat(r).isNotNull());
        }
    }

    @Nested
    @DisplayName("lastResult()")
    class LastResult {

        @Test
        @DisplayName("returns null before scenario is run")
        void nullBeforeRun() {
            assertThat(runner.lastResult(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT)).isNull();
        }

        @Test
        @DisplayName("returns the result after running the scenario")
        void returnsResultAfterRun() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            ChaosScenarioResult result = runner.lastResult(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);
            assertThat(result).isNotNull();
            assertThat(result.scenario()).isEqualTo(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);
        }
    }

    @Nested
    @DisplayName("generateMarkdownReport()")
    class MarkdownReport {

        @Test
        @DisplayName("report contains scenario name after run")
        void reportContainsScenarioName() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            String report = runner.generateMarkdownReport();

            assertThat(report).contains("GATEWAY_100_PERCENT_TIMEOUT");
        }

        @Test
        @DisplayName("report is empty table when no scenarios have run")
        void emptyReportWhenNoRuns() {
            String report = runner.generateMarkdownReport();

            assertThat(report).contains("# Chaos Scenario Report");
            // No data rows — only header
            assertThat(report).doesNotContain("GATEWAY");
        }

        @Test
        @DisplayName("failed result appears as FAIL in report")
        void failedResultInReport() {
            when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                    .thenReturn(Collections.singletonList(new Object[]{1L, 2L}));

            runner.run(ChaosScenario.GATEWAY_50_PERCENT_FAILURE);

            String report = runner.generateMarkdownReport();
            assertThat(report).contains("FAIL");
        }
    }

    @Nested
    @DisplayName("Metrics")
    class Metrics {

        @Test
        @DisplayName("scenarios run counter increments on each run() call")
        void scenariosRunCounterIncrements() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);
            runner.run(ChaosScenario.OUTBOX_HANDLER_EXCEPTION);

            double count = meterRegistry.counter(ChaosScenarioRunner.METRIC_SCENARIOS_RUN).count();
            assertThat(count).isEqualTo(2.0);
        }

        @Test
        @DisplayName("invariant violations counter increments on failure")
        void violationsCounterIncrements() {
            when(paymentAttemptRepository.findDuplicateSucceededAttemptsByIntent())
                    .thenReturn(Collections.singletonList(new Object[]{1L, 2L}));

            runner.run(ChaosScenario.GATEWAY_50_PERCENT_FAILURE);

            double count = meterRegistry.counter(ChaosScenarioRunner.METRIC_INVARIANT_VIOLATIONS).count();
            assertThat(count).isEqualTo(1.0);
        }

        @Test
        @DisplayName("violations counter does not increment on passing scenario")
        void violationsCounterStaysZeroOnPass() {
            runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);

            double count = meterRegistry.counter(ChaosScenarioRunner.METRIC_INVARIANT_VIOLATIONS).count();
            assertThat(count).isEqualTo(0.0);
        }
    }
}
