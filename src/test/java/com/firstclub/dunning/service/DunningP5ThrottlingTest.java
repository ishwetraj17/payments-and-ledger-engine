package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * P5 — Adaptive Throttling: {@link DunningThrottleController} unit tests.
 *
 * <h3>Invariant verified</h3>
 * <p>The operational mode must reflect real-time gateway health:
 * NORMAL when all signals are nominal, THROTTLED when any single degradation
 * signal fires (failure rate ≥ 40%, CB non-CLOSED, or queue depth > 500),
 * and SAFE when the failure rate reaches crisis level (≥ 70%).
 * The sliding window must trim itself to exactly {@link DunningThrottleController#SAMPLE_WINDOW}
 * entries so that old stale outcomes do not permanently bias the mode.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("P5 — DunningThrottleController adaptive throttling")
class DunningP5ThrottlingTest {

    @Mock private DunningGatewayCircuitBreaker circuitBreaker;
    @Mock private DunningAttemptRepository     dunningAttemptRepository;

    private DunningThrottleController throttleController;

    @BeforeEach
    void setUp() {
        throttleController = new DunningThrottleController(circuitBreaker, dunningAttemptRepository);
        // Default: healthy state — lenient because FailureRate and BatchSize tests do not call currentMode()
        lenient().when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.CLOSED);
        lenient().when(dunningAttemptRepository.countByStatus(DunningStatus.SCHEDULED)).thenReturn(0L);
    }

    // ── Failure rate calculation ───────────────────────────────────────────────

    @Nested
    @DisplayName("Sliding-window failure rate")
    class FailureRate {

        @Test
        @DisplayName("empty window returns 0.0")
        void emptyWindow_returnsZero() {
            assertThat(throttleController.recentFailureRate()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("all successes returns 0.0")
        void allSuccess_returnsZero() {
            for (int i = 0; i < 10; i++) throttleController.recordGatewayOutcome(true);
            assertThat(throttleController.recentFailureRate()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("all failures returns 1.0")
        void allFailures_returnsOne() {
            for (int i = 0; i < 10; i++) throttleController.recordGatewayOutcome(false);
            assertThat(throttleController.recentFailureRate()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("3 failures out of 10 returns 0.3")
        void mixedOutcomes_returnsCorrectRate() {
            for (int i = 0; i < 7; i++) throttleController.recordGatewayOutcome(true);
            for (int i = 0; i < 3; i++) throttleController.recordGatewayOutcome(false);
            assertThat(throttleController.recentFailureRate()).isCloseTo(0.3, org.assertj.core.data.Offset.offset(0.001));
        }

        @Test
        @DisplayName("window trims to SAMPLE_WINDOW entries; oldest outcome evicted")
        void slidingWindow_trimmingEvictsOldestOutcomes() {
            // Fill window with 50 failures
            for (int i = 0; i < DunningThrottleController.SAMPLE_WINDOW; i++) {
                throttleController.recordGatewayOutcome(false);
            }
            assertThat(throttleController.recentFailureRate()).isEqualTo(1.0);

            // Add 10 successes — the 10 oldest failures are evicted; window = 40 failures + 10 successes
            for (int i = 0; i < 10; i++) throttleController.recordGatewayOutcome(true);

            double rate = throttleController.recentFailureRate();
            // Expected: 40 / 50 = 0.80
            assertThat(rate).isCloseTo(0.80, org.assertj.core.data.Offset.offset(0.001));
        }
    }

    // ── Operational mode transitions ──────────────────────────────────────────

    @Nested
    @DisplayName("Operational mode computation")
    class OperationalMode {

        @Test
        @DisplayName("all nominal signals → NORMAL")
        void allNominal_returnsNormal() {
            // No failures recorded, CB CLOSED, queue = 0 (from setUp)
            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.NORMAL);
        }

        @Test
        @DisplayName("failure rate ≥ 40% → THROTTLED")
        void failureRate40Percent_returnsThrottled() {
            // 4 failures, 6 successes → 40%
            for (int i = 0; i < 6; i++) throttleController.recordGatewayOutcome(true);
            for (int i = 0; i < 4; i++) throttleController.recordGatewayOutcome(false);

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
        }

        @Test
        @DisplayName("failure rate ≥ 70% → SAFE")
        void failureRate70Percent_returnsSafe() {
            // 7 failures, 3 successes → 70%
            for (int i = 0; i < 3; i++) throttleController.recordGatewayOutcome(true);
            for (int i = 0; i < 7; i++) throttleController.recordGatewayOutcome(false);

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.SAFE);
        }

        @Test
        @DisplayName("CB OPEN (low failure rate) → THROTTLED")
        void circuitBreakerOpen_returnsThrottled() {
            when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.OPEN);
            // No failures recorded — failure rate signal is healthy

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
        }

        @Test
        @DisplayName("CB HALF_OPEN (low failure rate) → THROTTLED")
        void circuitBreakerHalfOpen_returnsThrottled() {
            when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.HALF_OPEN);

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
        }

        @Test
        @DisplayName("queue depth > 500 (low failure rate, CB CLOSED) → THROTTLED")
        void queueDepthExceeded_returnsThrottled() {
            when(dunningAttemptRepository.countByStatus(DunningStatus.SCHEDULED)).thenReturn(501L);

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
        }

        @Test
        @DisplayName("queue depth exactly 500 (not exceeded) → NORMAL")
        void queueDepth500Exactly_returnsNormal() {
            when(dunningAttemptRepository.countByStatus(DunningStatus.SCHEDULED)).thenReturn(500L);

            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.NORMAL);
        }

        @Test
        @DisplayName("failure rate ≥ 70% takes priority over CB state → SAFE")
        void failureRateSafePriorityOverCb() {
            when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.OPEN);
            for (int i = 0; i < 3; i++) throttleController.recordGatewayOutcome(true);
            for (int i = 0; i < 7; i++) throttleController.recordGatewayOutcome(false);

            // SAFE takes priority over THROTTLED (CB OPEN)
            assertThat(throttleController.currentMode()).isEqualTo(DunningOperationalMode.SAFE);
        }
    }

    // ── Effective batch sizes ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Effective batch size per mode")
    class BatchSize {

        @Test
        @DisplayName("NORMAL → 100")
        void normal_returns100() {
            assertThat(throttleController.effectiveBatchSize(DunningOperationalMode.NORMAL)).isEqualTo(100);
        }

        @Test
        @DisplayName("THROTTLED → 25")
        void throttled_returns25() {
            assertThat(throttleController.effectiveBatchSize(DunningOperationalMode.THROTTLED)).isEqualTo(25);
        }

        @Test
        @DisplayName("SAFE → 10")
        void safe_returns10() {
            assertThat(throttleController.effectiveBatchSize(DunningOperationalMode.SAFE)).isEqualTo(10);
        }
    }
}
