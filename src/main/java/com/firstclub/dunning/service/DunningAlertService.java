package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * In-process alert service for the dunning pipeline.
 *
 * <p>Monitors system health indicators and emits structured log alerts with
 * Micrometer counters when thresholds are exceeded.  All detection is
 * in-process (no external alerting system).
 *
 * <h3>Alert types</h3>
 * <ul>
 *   <li>{@link AlertType#STUCK_INITIATED_LOGS} — too many execution logs stuck in INITIATED</li>
 *   <li>{@link AlertType#STUCK_IN_PROGRESS} — too many attempts stuck IN_PROGRESS without a PI</li>
 *   <li>{@link AlertType#GATEWAY_FAILURE_SPIKE} — burst of gateway failures in the current run</li>
 *   <li>{@link AlertType#RECOVERY_SPIKE} — unusually high recovery volume (system instability signal)</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DunningAlertService {

    static final int STUCK_INITIATED_THRESHOLD   = 10;
    static final int STUCK_IN_PROGRESS_THRESHOLD = 5;
    static final int GATEWAY_FAILURE_THRESHOLD   = 10;
    static final int RECOVERY_SPIKE_THRESHOLD    = 20;

    private final DunningExecutionLogRepository executionLogRepository;
    private final DunningAttemptRepository      dunningAttemptRepository;
    private final DunningMetrics                dunningMetrics;

    // ── Alert model ───────────────────────────────────────────────────────────

    public enum AlertType {
        STUCK_INITIATED_LOGS,
        STUCK_IN_PROGRESS,
        GATEWAY_FAILURE_SPIKE,
        RECOVERY_SPIKE,
        // P5 additions
        SUSTAINED_GATEWAY_FAILURE,
        RETRY_EXPLOSION,
        RECONCILIATION_ANOMALY
    }

    // ── P5 thresholds ─────────────────────────────────────────────────────────

    /** Rolling-window gateway failure rate above which a batch is flagged as high-failure. */
    static final double P5_GATEWAY_FAILURE_RATE_THRESHOLD = 0.50;

    /** Consecutive high-failure batches required before SUSTAINED_GATEWAY_FAILURE fires. */
    static final int P5_CONSECUTIVE_BATCHES_THRESHOLD = 3;

    /** Retry amplification factor above which RETRY_EXPLOSION fires. */
    static final double P5_RETRY_AMPLIFICATION_THRESHOLD = 3.0;

    // Consecutive high-failure batch counter — resets to 0 on a healthy batch.
    private final AtomicInteger consecutiveHighFailureBatches = new AtomicInteger(0);

    public enum AlertSeverity { INFO, WARN, CRITICAL }

    /**
     * Immutable alert payload emitted when a threshold is breached.
     *
     * @param alertType   type of anomaly detected
     * @param severity    INFO / WARN / CRITICAL
     * @param entityCount number of affected entities at detection time
     * @param sampleIds   up to 5 entity IDs for rapid triage (attempt IDs or log IDs)
     */
    public record DunningAlert(
            AlertType    alertType,
            AlertSeverity severity,
            int          entityCount,
            List<Long>   sampleIds
    ) {}

    // ── Alert checks ──────────────────────────────────────────────────────────

    /**
     * Checks whether too many execution logs are stuck in the INITIATED state.
     *
     * <p>Also updates the {@code dunning_initiated_stuck_count} gauge regardless of
     * whether the threshold is breached, so the gauge is always current.
     *
     * @param threshold only logs older than this timestamp are considered stuck
     * @return non-empty if the threshold was breached
     */
    public Optional<DunningAlert> checkStuckInitiated(LocalDateTime threshold) {
        List<DunningExecutionLog> stuck = executionLogRepository
                .findByStateAndUpdatedAtBefore(ExecutionState.INITIATED, threshold);
        dunningMetrics.updateStuckInitiatedCount(stuck.size());
        if (stuck.size() < STUCK_INITIATED_THRESHOLD) {
            return Optional.empty();
        }
        List<Long> samples = stuck.stream()
                .map(DunningExecutionLog::getAttemptId)
                .limit(5)
                .collect(Collectors.toList());
        DunningAlert alert = new DunningAlert(AlertType.STUCK_INITIATED_LOGS,
                AlertSeverity.WARN, stuck.size(), samples);
        emit(alert);
        return Optional.of(alert);
    }

    /**
     * Checks whether too many V1 attempts are stuck IN_PROGRESS without a PI.
     *
     * <p>Also updates the {@code dunning_in_progress_stuck_count} gauge.
     *
     * @param threshold only attempts older than this timestamp are considered stuck
     * @return non-empty if the threshold was breached
     */
    public Optional<DunningAlert> checkStuckInProgress(LocalDateTime threshold) {
        List<DunningAttempt> stuck = dunningAttemptRepository
                .findStaleInProgressV1Attempts(threshold);
        dunningMetrics.updateStuckInProgressCount(stuck.size());
        if (stuck.size() < STUCK_IN_PROGRESS_THRESHOLD) {
            return Optional.empty();
        }
        List<Long> samples = stuck.stream()
                .map(DunningAttempt::getId)
                .limit(5)
                .collect(Collectors.toList());
        DunningAlert alert = new DunningAlert(AlertType.STUCK_IN_PROGRESS,
                AlertSeverity.WARN, stuck.size(), samples);
        emit(alert);
        return Optional.of(alert);
    }

    /**
     * Checks whether the current scheduler run experienced a gateway failure spike.
     *
     * <p>The caller (e.g. a scheduler cron wrapper) passes the count of gateway failures
     * from the most recent batch run.  This avoids a DB round-trip and keeps the
     * rolling-window logic in the scheduler layer.
     *
     * @param recentFailureCount number of gateway failures in the current batch run
     * @return non-empty if the threshold was breached
     */
    public Optional<DunningAlert> checkGatewayFailureSpike(int recentFailureCount) {
        if (recentFailureCount < GATEWAY_FAILURE_THRESHOLD) {
            return Optional.empty();
        }
        DunningAlert alert = new DunningAlert(AlertType.GATEWAY_FAILURE_SPIKE,
                AlertSeverity.CRITICAL, recentFailureCount, List.of());
        emit(alert);
        return Optional.of(alert);
    }

    /**
     * Checks whether the recovery service processed an unusually large number of items,
     * which may indicate systemic instability.
     *
     * @param recentRecoveryCount total recovery operations in the most recent recovery run
     * @return non-empty if the threshold was breached
     */
    public Optional<DunningAlert> checkRecoverySpike(int recentRecoveryCount) {
        if (recentRecoveryCount < RECOVERY_SPIKE_THRESHOLD) {
            return Optional.empty();
        }
        DunningAlert alert = new DunningAlert(AlertType.RECOVERY_SPIKE,
                AlertSeverity.WARN, recentRecoveryCount, List.of());
        emit(alert);
        return Optional.of(alert);
    }

    // ── P5 batch and reconciliation evaluation ────────────────────────────────

    /**
     * Evaluates alert conditions at the end of a scheduler batch.
     *
     * <p>Two conditions are checked:
     * <ol>
     *   <li>Sustained gateway failure: fires after {@link #P5_CONSECUTIVE_BATCHES_THRESHOLD}
     *       consecutive batches where the rolling failure rate ≥ {@link #P5_GATEWAY_FAILURE_RATE_THRESHOLD}.</li>
     *   <li>Retry explosion: fires when the retry amplification factor exceeds
     *       {@link #P5_RETRY_AMPLIFICATION_THRESHOLD}.</li>
     * </ol>
     *
     * @param mode             operational mode the batch ran under
     * @param recentFailureRate rolling gateway failure rate from {@code DunningThrottleController}
     */
    public void evaluateAfterBatch(DunningOperationalMode mode, double recentFailureRate) {
        // Alert 1: sustained gateway failure spike
        if (recentFailureRate >= P5_GATEWAY_FAILURE_RATE_THRESHOLD) {
            int consecutive = consecutiveHighFailureBatches.incrementAndGet();
            if (consecutive >= P5_CONSECUTIVE_BATCHES_THRESHOLD) {
                emit(new DunningAlert(AlertType.SUSTAINED_GATEWAY_FAILURE,
                        AlertSeverity.CRITICAL, consecutive, List.of()));
                log.error("[dunning-alert] {} — failure rate {:.1f}% sustained over {} consecutive batch(es); "
                                + "subsystem=gateway; "
                                + "mitigation=reduce retry budget or manually activate SAFE mode",
                        AlertType.SUSTAINED_GATEWAY_FAILURE,
                        recentFailureRate * 100,
                        consecutive);
            }
        } else {
            consecutiveHighFailureBatches.set(0);
        }

        // Alert 2: retry explosion
        double amplification = dunningMetrics.getRetryAmplificationFactor();
        if (amplification > P5_RETRY_AMPLIFICATION_THRESHOLD) {
            emit(new DunningAlert(AlertType.RETRY_EXPLOSION, AlertSeverity.WARN, 0, List.of()));
            log.warn("[dunning-alert] {} — retry amplification {:.2f}x exceeds {}x; "
                            + "subsystem=retry_budget; "
                            + "mitigation=reduce BUDGET_PER_MINUTE or enable SAFE mode",
                    AlertType.RETRY_EXPLOSION, amplification, P5_RETRY_AMPLIFICATION_THRESHOLD);
        }
    }

    /**
     * Evaluates alert conditions at the end of a reconciliation run.
     *
     * <p>Fires {@link AlertType#RECONCILIATION_ANOMALY} if any dangerous mismatches
     * (attempt=FAILED, log=SUCCESS) were detected.  These indicate potential double-capture
     * scenarios and require immediate manual investigation.
     *
     * @param dangerous number of dangerous mismatches found in this reconciliation cycle
     */
    public void evaluateAfterReconciliation(int dangerous) {
        if (dangerous > 0) {
            emit(new DunningAlert(AlertType.RECONCILIATION_ANOMALY,
                    AlertSeverity.CRITICAL, dangerous, List.of()));
            log.error("[dunning-alert] {} — {} dangerous mismatch(es) where attempt=FAILED but log=SUCCESS; "
                            + "subsystem=reconciliation; "
                            + "mitigation=investigate dunning_execution_log for captured funds on failed attempts",
                    AlertType.RECONCILIATION_ANOMALY, dangerous);
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private void emit(DunningAlert alert) {
        dunningMetrics.incrementAlert(alert.alertType().name(), alert.severity().name());
        String msg = "DUNNING ALERT [{}] severity={} entityCount={} sampleIds={}";
        switch (alert.severity()) {
            case CRITICAL -> log.error(msg, alert.alertType(), alert.severity(),
                    alert.entityCount(), alert.sampleIds());
            case WARN     -> log.warn(msg, alert.alertType(), alert.severity(),
                    alert.entityCount(), alert.sampleIds());
            default       -> log.info(msg, alert.alertType(), alert.severity(),
                    alert.entityCount(), alert.sampleIds());
        }
    }
}
