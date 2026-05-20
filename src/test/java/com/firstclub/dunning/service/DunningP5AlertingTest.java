package com.firstclub.dunning.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P5 — Alerting Logic: {@link DunningAlertService} P5 evaluation methods.
 *
 * <h3>Invariants verified</h3>
 * <ul>
 *   <li>{@link DunningAlertService#evaluateAfterBatch} fires SUSTAINED_GATEWAY_FAILURE
 *       only after 3 consecutive high-failure batches, and resets the counter on a healthy batch.</li>
 *   <li>{@link DunningAlertService#evaluateAfterBatch} fires RETRY_EXPLOSION when the
 *       retry amplification factor exceeds 3.0x.</li>
 *   <li>{@link DunningAlertService#evaluateAfterReconciliation} fires RECONCILIATION_ANOMALY
 *       for any dangerous mismatch count > 0, and is silent when count == 0.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("P5 — DunningAlertService alerting logic")
class DunningP5AlertingTest {

    @Mock private com.firstclub.dunning.repository.DunningExecutionLogRepository executionLogRepository;
    @Mock private com.firstclub.dunning.repository.DunningAttemptRepository      dunningAttemptRepository;

    private SimpleMeterRegistry meterRegistry;
    private DunningMetrics      dunningMetrics;
    private DunningAlertService alertService;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        dunningMetrics = new DunningMetrics(meterRegistry);
        alertService   = new DunningAlertService(
                executionLogRepository, dunningAttemptRepository, dunningMetrics);
    }

    // ── Sustained gateway failure ─────────────────────────────────────────────

    @Nested
    @DisplayName("SUSTAINED_GATEWAY_FAILURE alert")
    class SustainedGatewayFailure {

        @Test
        @DisplayName("1 high-failure batch — no alert emitted")
        void oneHighFailureBatch_noAlert() {
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);

            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("2 consecutive high-failure batches — no alert yet")
        void twoConsecutiveBatches_noAlert() {
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.55);

            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("3 consecutive high-failure batches → SUSTAINED_GATEWAY_FAILURE fires")
        void threeConsecutiveBatches_alertFires() {
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.55);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.52);

            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("4 consecutive high-failure batches → SUSTAINED_GATEWAY_FAILURE fires again")
        void fourConsecutiveBatches_alertFiresTwice() {
            for (int i = 0; i < 4; i++) {
                alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);
            }

            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(2.0);
        }

        @Test
        @DisplayName("2 high → 1 healthy → 2 high: counter resets on healthy batch; no alert")
        void healthyBatchResetsCounter() {
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.55);
            // healthy batch — failure rate below threshold
            alertService.evaluateAfterBatch(DunningOperationalMode.NORMAL, 0.10);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.60);
            alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, 0.55);

            // Counter restarted after healthy batch — only 2 more high batches, not 3
            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("exactly-threshold failure rate (0.50) → counted as high-failure")
        void exactThreshold_countedAsHighFailure() {
            double threshold = DunningAlertService.P5_GATEWAY_FAILURE_RATE_THRESHOLD;
            for (int i = 0; i < DunningAlertService.P5_CONSECUTIVE_BATCHES_THRESHOLD; i++) {
                alertService.evaluateAfterBatch(DunningOperationalMode.THROTTLED, threshold);
            }

            assertThat(alertCounter("SUSTAINED_GATEWAY_FAILURE", "CRITICAL")).isEqualTo(1.0);
        }
    }

    // ── Retry explosion ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("RETRY_EXPLOSION alert")
    class RetryExplosion {

        @Test
        @DisplayName("amplification ≤ 3.0 — no alert")
        void amplificationAtThreshold_noAlert() {
            // 30 successes, 90 retries → amplification exactly 3.0 (not > 3.0)
            for (int i = 0; i < 30; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 90; i++) dunningMetrics.incrementRetry("retriable_transient");

            alertService.evaluateAfterBatch(DunningOperationalMode.NORMAL, 0.10);

            assertThat(alertCounter("RETRY_EXPLOSION", "WARN")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("amplification > 3.0 → RETRY_EXPLOSION fires")
        void amplificationAboveThreshold_alertFires() {
            // 10 successes, 31 retries → amplification = 3.1
            for (int i = 0; i < 10; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 31; i++) dunningMetrics.incrementRetry("retriable_transient");

            alertService.evaluateAfterBatch(DunningOperationalMode.NORMAL, 0.10);

            assertThat(alertCounter("RETRY_EXPLOSION", "WARN")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("no gateway activity — amplification = 0.0; no alert")
        void noActivity_noAlert() {
            alertService.evaluateAfterBatch(DunningOperationalMode.NORMAL, 0.0);

            assertThat(alertCounter("RETRY_EXPLOSION", "WARN")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("retries with zero successes → amplification uses max(1, successes); fires when retries > 3")
        void retriesWithZeroSuccesses_alertFires() {
            // 0 successes, 4 retries → retries/max(1,0) = 4/1 = 4.0 > 3.0
            for (int i = 0; i < 4; i++) dunningMetrics.incrementRetry("retriable_transient");

            alertService.evaluateAfterBatch(DunningOperationalMode.NORMAL, 0.10);

            assertThat(alertCounter("RETRY_EXPLOSION", "WARN")).isEqualTo(1.0);
        }
    }

    // ── Reconciliation anomaly ────────────────────────────────────────────────

    @Nested
    @DisplayName("RECONCILIATION_ANOMALY alert")
    class ReconciliationAnomaly {

        @Test
        @DisplayName("dangerous=0 — no alert emitted")
        void zeroDangerous_noAlert() {
            alertService.evaluateAfterReconciliation(0);

            assertThat(alertCounter("RECONCILIATION_ANOMALY", "CRITICAL")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("dangerous=1 → RECONCILIATION_ANOMALY fires")
        void oneDangerous_alertFires() {
            alertService.evaluateAfterReconciliation(1);

            assertThat(alertCounter("RECONCILIATION_ANOMALY", "CRITICAL")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("dangerous=5 → alert fires once (one emit per invocation)")
        void fiveDangerous_alertFiresOnce() {
            alertService.evaluateAfterReconciliation(5);

            assertThat(alertCounter("RECONCILIATION_ANOMALY", "CRITICAL")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("multiple reconciliation runs: each with dangerous>0 fires independently")
        void multipleRuns_eachFires() {
            alertService.evaluateAfterReconciliation(2);
            alertService.evaluateAfterReconciliation(3);

            assertThat(alertCounter("RECONCILIATION_ANOMALY", "CRITICAL")).isEqualTo(2.0);
        }

        @Test
        @DisplayName("dangerous=0 between two anomalous runs — only anomalous runs emit")
        void zeroRunBetweenAnomalies_onlyAnomalousFire() {
            alertService.evaluateAfterReconciliation(1);
            alertService.evaluateAfterReconciliation(0);
            alertService.evaluateAfterReconciliation(1);

            assertThat(alertCounter("RECONCILIATION_ANOMALY", "CRITICAL")).isEqualTo(2.0);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double alertCounter(String alertType, String severity) {
        try {
            return meterRegistry.counter(
                    "dunning_alert_total",
                    "alert_type", alertType,
                    "severity", severity
            ).count();
        } catch (Exception e) {
            return 0.0;
        }
    }
}
