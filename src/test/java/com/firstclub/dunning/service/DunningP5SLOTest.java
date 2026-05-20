package com.firstclub.dunning.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P5 — SLO Definition: {@link DunningSLOMonitor} unit tests.
 *
 * <h3>Invariants verified</h3>
 * <ul>
 *   <li>SLO checks are skipped until at least {@link DunningSLOMonitor#SLO_MIN_SAMPLE_SIZE}
 *       gateway calls have been recorded (prevents false positives at startup).</li>
 *   <li>Success rate below {@link DunningSLOMonitor#SLO_MIN_SUCCESS_RATE} (85%) increments
 *       {@code dunning_slo_breach_total{slo="success_rate"}}.</li>
 *   <li>Retry amplification above {@link DunningSLOMonitor#SLO_MAX_RETRY_AMPLIFICATION}
 *       (3.0x) increments {@code dunning_slo_breach_total{slo="retry_amplification"}}.</li>
 *   <li>When both SLOs are met, no breach counters are incremented.</li>
 * </ul>
 */
@DisplayName("P5 — DunningSLOMonitor SLO compliance")
class DunningP5SLOTest {

    private SimpleMeterRegistry meterRegistry;
    private DunningMetrics      dunningMetrics;
    private DunningSLOMonitor   sloMonitor;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        dunningMetrics = new DunningMetrics(meterRegistry);
        sloMonitor     = new DunningSLOMonitor(dunningMetrics);
    }

    // ── Success-rate SLO ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("Success-rate SLO (≥ 85%)")
    class SuccessRateSLO {

        @Test
        @DisplayName("sample below MIN_SAMPLE_SIZE — success-rate check skipped even if rate is 0%")
        void belowSampleSize_rateCheckSkipped() {
            int below = DunningSLOMonitor.SLO_MIN_SAMPLE_SIZE - 1;
            for (int i = 0; i < below; i++) dunningMetrics.incrementGatewayFailure("declined");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("success rate < 85% with sample ≥ MIN_SAMPLE_SIZE → breach recorded")
        void lowSuccessRate_breachRecorded() {
            // 2 successes out of 10 = 20% — well below 85%
            for (int i = 0; i < 2; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 8; i++) dunningMetrics.incrementGatewayFailure("declined");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("success rate exactly 85% — no breach (at-target is not a breach)")
        void successRateExactly85_noBreach() {
            // 85 successes + 15 failures = exactly 85%
            for (int i = 0; i < 85; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 15; i++) dunningMetrics.incrementGatewayFailure("declined");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("success rate > 85% — no breach")
        void successRateAbove85_noBreach() {
            // 90 successes + 10 failures = 90%
            for (int i = 0; i < 90; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 10; i++) dunningMetrics.incrementGatewayFailure("declined");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("100% success rate — no breach")
        void allSuccess_noBreach() {
            for (int i = 0; i < DunningSLOMonitor.SLO_MIN_SAMPLE_SIZE; i++) {
                dunningMetrics.incrementGatewaySuccess();
            }

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("repeated checkSLOs calls accumulate breach counts independently")
        void repeatedChecks_accumulateBreachCount() {
            // 5 successes + 5 failures = 50% — breach every call
            for (int i = 0; i < 5; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 5; i++) dunningMetrics.incrementGatewayFailure("declined");

            sloMonitor.checkSLOs();
            sloMonitor.checkSLOs();
            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(3.0);
        }
    }

    // ── Retry amplification SLO ───────────────────────────────────────────────

    @Nested
    @DisplayName("Retry amplification SLO (≤ 3.0x)")
    class RetryAmplificationSLO {

        @Test
        @DisplayName("amplification ≤ 3.0 — no breach (sample check not required)")
        void amplificationAtOrBelowLimit_noBreach() {
            // 10 successes, 30 retries → exactly 3.0
            for (int i = 0; i < 10; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 30; i++) dunningMetrics.incrementRetry("retriable_transient");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("retry_amplification")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("amplification > 3.0 → breach recorded regardless of sample size")
        void amplificationAboveLimit_breachRecorded() {
            // 1 success, 4 retries → amplification = 4.0
            dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 4; i++) dunningMetrics.incrementRetry("retriable_transient");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("retry_amplification")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("no gateway activity — amplification = 0.0; no breach")
        void noActivity_amplificationZero_noBreach() {
            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("retry_amplification")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("retries with zero successes: amplification = retries/1; breach when retries > 3")
        void retriesWithZeroSuccesses_amplificationUsesMinOne() {
            // 4 retries, 0 successes → amplification = 4/1 = 4.0
            for (int i = 0; i < 4; i++) dunningMetrics.incrementRetry("retriable_transient");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("retry_amplification")).isEqualTo(1.0);
        }
    }

    // ── Both SLOs met ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Both SLOs met — no breaches")
    class BothSLOsMet {

        @Test
        @DisplayName("100% success, 0 retries → no breach")
        void perfectHealth_noBreach() {
            for (int i = 0; i < 20; i++) dunningMetrics.incrementGatewaySuccess();

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
            assertThat(sloBreachCount("retry_amplification")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("90% success, 1.0x amplification → no breach")
        void nominalHealth_noBreach() {
            // 90 successes, 10 failures, 90 retries → rate=90%, amplification=1.0
            for (int i = 0; i < 90; i++) dunningMetrics.incrementGatewaySuccess();
            for (int i = 0; i < 10; i++) dunningMetrics.incrementGatewayFailure("declined");
            for (int i = 0; i < 90; i++) dunningMetrics.incrementRetry("retriable_transient");

            sloMonitor.checkSLOs();

            assertThat(sloBreachCount("success_rate")).isEqualTo(0.0);
            assertThat(sloBreachCount("retry_amplification")).isEqualTo(0.0);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double sloBreachCount(String sloName) {
        try {
            return meterRegistry.counter("dunning_slo_breach_total", "slo", sloName).count();
        } catch (Exception e) {
            return 0.0;
        }
    }
}
