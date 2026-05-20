package com.firstclub.dunning.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Centralised metrics facade for the V1 dunning pipeline.
 *
 * <h3>Metric namespacing</h3>
 * <ul>
 *   <li>Counters — {@code dunning_attempt_*}, {@code dunning_gateway_*},
 *       {@code dunning_recovery_*}, {@code dunning_alert_*}</li>
 *   <li>Timers — {@code dunning_attempt_latency_ms}, {@code dunning_phase_[a|b|c]_latency_ms}</li>
 *   <li>Gauges — {@code dunning_in_progress_stuck_count}, {@code dunning_initiated_stuck_count}</li>
 * </ul>
 *
 * <h3>Double-count prevention rules</h3>
 * <ul>
 *   <li>Gateway metrics are incremented <em>only</em> when the gateway is actually called;
 *       replay paths that short-circuit via the execution log must <em>not</em> increment them.</li>
 *   <li>Attempt-processed / attempt-failed are incremented after Phase C completes.</li>
 *   <li>Recovery metrics use a separate namespace and must not influence attempt counters.</li>
 * </ul>
 */
@Component
@Slf4j
public class DunningMetrics {

    private static final String ATTEMPT_PROCESSED    = "dunning_attempt_processed_total";
    private static final String ATTEMPT_FAILED       = "dunning_attempt_failed_total";
    private static final String GATEWAY_SUCCESS      = "dunning_gateway_success_total";
    private static final String GATEWAY_FAILURE      = "dunning_gateway_failure_total";
    private static final String RECOVERY_LOG_FIXED   = "dunning_recovery_log_fixed_total";
    private static final String RECOVERY_ATT_RESET   = "dunning_recovery_attempt_reset_total";
    private static final String ATTEMPT_LATENCY      = "dunning_attempt_latency_ms";
    private static final String PHASE_LATENCY_PREFIX = "dunning_phase_";
    private static final String PHASE_LATENCY_SUFFIX = "_latency_ms";

    private static final String CB_REJECTED            = "dunning_cb_rejected_total";
    private static final String RETRY_TOTAL            = "dunning_retry_total";
    private static final String RECON_FIXED            = "dunning_reconciliation_fixed_total";
    private static final String RECON_ANOMALY          = "dunning_reconciliation_anomaly_total";

    // P5 metric names
    private static final String RETRY_BUDGET_EXHAUSTED = "dunning_retry_budget_exhausted_total";
    private static final String SLO_BREACH_TOTAL       = "dunning_slo_breach_total";
    private static final String OPERATIONAL_MODE_GAUGE = "dunning_operational_mode";

    private final MeterRegistry registry;

    private final AtomicLong stuckInProgressCount  = new AtomicLong(0);
    private final AtomicLong stuckInitiatedCount   = new AtomicLong(0);
    private final AtomicLong inFlightCount          = new AtomicLong(0);
    private final AtomicLong circuitBreakerState    = new AtomicLong(0); // CLOSED=0,OPEN=1,HALF_OPEN=2

    // P5: cumulative counters for success-rate and retry-amplification computation
    private final AtomicLong gatewaySuccessCount    = new AtomicLong(0);
    private final AtomicLong gatewayFailureCount    = new AtomicLong(0);
    private final AtomicLong retryTotalCount        = new AtomicLong(0);
    private final AtomicLong operationalModeEncoded = new AtomicLong(0); // NORMAL=0,THROTTLED=1,SAFE=2

    public DunningMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("dunning_in_progress_stuck_count", stuckInProgressCount, AtomicLong::get)
             .description("Number of V1 dunning attempts stuck IN_PROGRESS without a PI")
             .register(registry);
        Gauge.builder("dunning_initiated_stuck_count", stuckInitiatedCount, AtomicLong::get)
             .description("Number of dunning execution logs stuck in INITIATED state")
             .register(registry);
        Gauge.builder("dunning_in_flight_count", inFlightCount, AtomicLong::get)
             .description("Number of V1 dunning attempts currently being processed")
             .register(registry);
        Gauge.builder("dunning_cb_state", circuitBreakerState, AtomicLong::get)
             .description("Dunning gateway circuit breaker state: CLOSED=0, OPEN=1, HALF_OPEN=2")
             .register(registry);
        Gauge.builder(OPERATIONAL_MODE_GAUGE, operationalModeEncoded, AtomicLong::get)
             .description("Current operational mode: NORMAL=0, THROTTLED=1, SAFE=2")
             .register(registry);
    }

    // ── Counters ──────────────────────────────────────────────────────────────

    /** Incremented after Phase C commits a terminal outcome (SUCCESS or FAILED). */
    public void incrementAttemptProcessed() {
        registry.counter(ATTEMPT_PROCESSED).increment();
    }

    /**
     * Incremented after Phase C commits a FAILED outcome.
     *
     * @param reason short failure label (e.g. {@code "gateway_declined"}, {@code "gateway_exception"})
     */
    public void incrementAttemptFailed(String reason) {
        registry.counter(ATTEMPT_FAILED, "reason", reason).increment();
    }

    /** Incremented when the gateway returns SUCCESS — never on cached/log replay paths. */
    public void incrementGatewaySuccess() {
        registry.counter(GATEWAY_SUCCESS).increment();
        gatewaySuccessCount.incrementAndGet();
    }

    /**
     * Incremented when the gateway returns FAILED or throws — never on cached/log replay paths.
     *
     * @param reason {@code "declined"} or {@code "exception"}
     */
    public void incrementGatewayFailure(String reason) {
        registry.counter(GATEWAY_FAILURE, "reason", reason).increment();
        gatewayFailureCount.incrementAndGet();
    }

    /**
     * Incremented when the recovery service advances a stale execution log to FAILED
     * or skips one that was already resolved by a live node.
     *
     * @param reasonCode one of the {@code REASON_*} constants in {@link DunningRecoveryService}
     */
    public void incrementRecoveryLogFixed(String reasonCode) {
        registry.counter(RECOVERY_LOG_FIXED, "reason", reasonCode).increment();
    }

    /**
     * Incremented when the recovery service resets an attempt to SCHEDULED or skips one
     * that was already resolved.
     *
     * @param reasonCode one of the {@code REASON_*} constants in {@link DunningRecoveryService}
     */
    public void incrementRecoveryAttemptReset(String reasonCode) {
        registry.counter(RECOVERY_ATT_RESET, "reason", reasonCode).increment();
    }

    /** Incremented when an alert fires. */
    public void incrementAlert(String alertType, String severity) {
        registry.counter("dunning_alert_total",
                "alert_type", alertType, "severity", severity).increment();
    }

    // ── Timers ────────────────────────────────────────────────────────────────

    /**
     * Returns the current nanosecond timestamp to be passed to the corresponding
     * {@code record*Latency} method.  Returns a primitive long so that Mockito
     * returns {@code 0L} by default, making the method safe in mocked contexts.
     */
    public long startTiming() {
        return System.nanoTime();
    }

    /**
     * Records total end-to-end attempt latency (Phase A + B + C combined).
     *
     * @param startNanos value from {@link #startTiming()}
     * @param outcome    {@code "success"} or {@code "failed"}
     */
    public void recordAttemptLatency(long startNanos, String outcome) {
        long nanos = System.nanoTime() - startNanos;
        registry.timer(ATTEMPT_LATENCY, "outcome", outcome)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    /**
     * Records per-phase latency.
     *
     * @param startNanos value from {@link #startTiming()}
     * @param phase      {@code "a"}, {@code "b"}, or {@code "c"}
     * @param outcome    {@code "success"}, {@code "failed"}, or {@code "skip"}
     */
    public void recordPhaseLatency(long startNanos, String phase, String outcome) {
        long nanos = System.nanoTime() - startNanos;
        registry.timer(PHASE_LATENCY_PREFIX + phase + PHASE_LATENCY_SUFFIX, "outcome", outcome)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    // ── Gauges ────────────────────────────────────────────────────────────────

    /**
     * Updates the IN_PROGRESS-stuck gauge with the latest count from an alert/recovery scan.
     * Call this every time the alert service queries for stale IN_PROGRESS attempts.
     */
    public void updateStuckInProgressCount(long count) {
        stuckInProgressCount.set(count);
    }

    /**
     * Updates the INITIATED-stuck gauge with the latest count from an alert/recovery scan.
     * Call this every time the alert service queries for stale INITIATED execution logs.
     */
    public void updateStuckInitiatedCount(long count) {
        stuckInitiatedCount.set(count);
    }

    // ── P4 Counters ──────────────────────────────────────────────────────────

    /** Incremented each time the circuit breaker rejects a call (OPEN state). */
    public void incrementCircuitBreakerRejected() {
        registry.counter(CB_REJECTED).increment();
    }

    /**
     * Incremented for retriable failures — transient gateway errors and circuit-open
     * rejections.  Tagged by reason code from {@link DunningRetryPolicy}.
     */
    public void incrementRetry(String reasonCode) {
        registry.counter(RETRY_TOTAL, "reason", reasonCode).increment();
        retryTotalCount.incrementAndGet();
    }

    /** Incremented when the reconciliation service corrects a state mismatch. */
    public void incrementReconciliationFixed(String reason) {
        registry.counter(RECON_FIXED, "reason", reason).increment();
    }

    /** Incremented when the reconciliation service finds a DANGEROUS mismatch (log only). */
    public void incrementReconciliationAnomaly(String reason) {
        registry.counter(RECON_ANOMALY, "reason", reason).increment();
    }

    // ── P4 Gauges ─────────────────────────────────────────────────────────────

    /**
     * Updates the dunning gateway circuit breaker state gauge.
     *
     * @param stateName Resilience4j state name: {@code "CLOSED"}, {@code "OPEN"},
     *                  or {@code "HALF_OPEN"}
     */
    public void recordCircuitBreakerState(String stateName) {
        long encoded = switch (stateName) {
            case "OPEN"      -> 1L;
            case "HALF_OPEN" -> 2L;
            default          -> 0L; // CLOSED or unknown
        };
        circuitBreakerState.set(encoded);
    }

    /** Updates the in-flight count gauge with the current number of actively processed attempts. */
    public void updateInFlightCount(int count) {
        inFlightCount.set(count);
    }

    // ── P5 Counters and Gauges ────────────────────────────────────────────────

    /** Incremented when a RETRIABLE attempt is dead-lettered due to budget exhaustion. */
    public void recordRetryBudgetExhausted() {
        registry.counter(RETRY_BUDGET_EXHAUSTED).increment();
    }

    /**
     * Incremented when an SLO threshold is breached.
     *
     * @param sloName short identifier for the SLO (e.g. {@code "success_rate"}, {@code "retry_amplification"})
     */
    public void recordSLOBreach(String sloName) {
        registry.counter(SLO_BREACH_TOTAL, "slo", sloName).increment();
    }

    /**
     * Updates the operational mode gauge.
     *
     * @param modeCode {@code "normal"}, {@code "throttled"}, or {@code "safe"}
     */
    public void recordOperationalMode(String modeCode) {
        long encoded = switch (modeCode) {
            case "throttled" -> 1L;
            case "safe"      -> 2L;
            default          -> 0L; // "normal" or unknown
        };
        operationalModeEncoded.set(encoded);
    }

    // ── P5 Accessors (for SLO monitor and alert service) ─────────────────────

    public long getGatewaySuccessCount() { return gatewaySuccessCount.get(); }
    public long getGatewayFailureCount() { return gatewayFailureCount.get(); }
    public long getRetryTotalCount()     { return retryTotalCount.get();     }
    public long getOperationalMode()     { return operationalModeEncoded.get(); }

    /**
     * Computes the current gateway success rate from cumulative counts.
     *
     * @return success rate in [0.0, 1.0]; returns {@code 1.0} when no calls have been made
     *         (no-data → assume healthy, consistent with {@link DunningThrottleController} behaviour)
     */
    public double getSuccessRate() {
        long total = gatewaySuccessCount.get() + gatewayFailureCount.get();
        if (total == 0) return 1.0;
        return (double) gatewaySuccessCount.get() / total;
    }

    /**
     * Computes the retry amplification factor: total retries / max(1, successful charges).
     *
     * <p>A factor &gt; 1.0 means the pipeline is retrying more than it is successfully charging.
     * Values above {@code 3.0} indicate a retry storm in progress.
     */
    public double getRetryAmplificationFactor() {
        long successes = gatewaySuccessCount.get();
        long retries   = retryTotalCount.get();
        return (double) retries / Math.max(1L, successes);
    }

    // ── Test accessors ────────────────────────────────────────────────────────

    public long getStuckInProgressCount() { return stuckInProgressCount.get(); }
    public long getStuckInitiatedCount()  { return stuckInitiatedCount.get();  }
    public long getInFlightCount()        { return inFlightCount.get();         }
    public long getCircuitBreakerState()  { return circuitBreakerState.get();   }

    Counter getCounter(String name, String... tags) {
        return registry.counter(name, tags);
    }

    Timer getTimer(String name, String... tags) {
        return registry.timer(name, tags);
    }
}
