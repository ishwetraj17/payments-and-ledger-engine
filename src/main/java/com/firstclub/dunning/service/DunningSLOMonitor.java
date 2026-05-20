package com.firstclub.dunning.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Monitors and enforces SLO compliance for the V1 dunning pipeline.
 *
 * <h3>Invariant protected</h3>
 * <p>The dunning pipeline must meet its published SLO targets at all times.  Without
 * explicit SLO checks, the system can drift into a sustained low-success-rate or
 * high-retry-amplification state that is visible only through aggregate dashboards
 * reviewed post-incident.
 *
 * <h3>Failure mode eliminated</h3>
 * <p>Undetected SLO drift: the pipeline processes attempts, everything looks operationally
 * healthy (no errors, no crashes), but the effective success rate has dropped below 85%
 * due to a high volume of gateway declines.  Without this monitor, no counter increments
 * and no alert fires.  With it, every scheduler batch that runs below-SLO increments
 * {@code dunning_slo_breach_total} with the specific SLO violated, making the drift
 * visible and alertable.
 *
 * <h3>SLO targets</h3>
 * <ul>
 *   <li><b>Success rate</b> ≥ {@link #SLO_MIN_SUCCESS_RATE} ({@value #SLO_MIN_SUCCESS_RATE}
 *       = 85%) — measured as successful gateway charges / total gateway calls.</li>
 *   <li><b>Retry amplification</b> ≤ {@link #SLO_MAX_RETRY_AMPLIFICATION}
 *       ({@value #SLO_MAX_RETRY_AMPLIFICATION}x) — retries / successful charges.  A factor
 *       above 3.0 means the system is doing more work to retry than to charge.</li>
 * </ul>
 *
 * <h3>Sample-size gate</h3>
 * <p>SLO checks are skipped until at least {@link #SLO_MIN_SAMPLE_SIZE} gateway calls have
 * been recorded.  This prevents false-positive breaches at service startup when only
 * a handful of attempts have been processed.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DunningSLOMonitor {

    /** Minimum gateway success rate required to satisfy the success-rate SLO. */
    public static final double SLO_MIN_SUCCESS_RATE        = 0.85;

    /** Maximum retry amplification factor (retries / charges) allowed by SLO. */
    public static final double SLO_MAX_RETRY_AMPLIFICATION = 3.0;

    /** Minimum number of gateway calls before SLO checks are applied. */
    public static final int    SLO_MIN_SAMPLE_SIZE         = 10;

    private final DunningMetrics dunningMetrics;

    /**
     * Evaluates all SLO conditions and records breaches via Micrometer.
     *
     * <p>Called by {@code DunningService.processDueAttempts()} at the end of every batch.
     * Each breach increments {@code dunning_slo_breach_total} tagged with the SLO name,
     * making the breach time-series visible in dashboards and alertable via Grafana/PD.
     */
    public void checkSLOs() {
        long totalProcessed = dunningMetrics.getGatewaySuccessCount()
                + dunningMetrics.getGatewayFailureCount();

        if (totalProcessed >= SLO_MIN_SAMPLE_SIZE) {
            double successRate = dunningMetrics.getSuccessRate();
            if (successRate < SLO_MIN_SUCCESS_RATE) {
                dunningMetrics.recordSLOBreach("success_rate");
                log.warn("[dunning-slo] success_rate breach — current={:.1f}% target>={}%; "
                                + "total_processed={}",
                        successRate * 100, SLO_MIN_SUCCESS_RATE * 100, totalProcessed);
            }
        }

        double amplification = dunningMetrics.getRetryAmplificationFactor();
        if (amplification > SLO_MAX_RETRY_AMPLIFICATION) {
            dunningMetrics.recordSLOBreach("retry_amplification");
            log.warn("[dunning-slo] retry_amplification breach — current={:.2f}x target<={}x",
                    amplification, SLO_MAX_RETRY_AMPLIFICATION);
        }
    }
}
