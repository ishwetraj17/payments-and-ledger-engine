package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Recovery service for stuck V1 dunning executions.
 *
 * <h3>Recovered scenarios</h3>
 * <ol>
 *   <li><b>Stale INITIATED execution log</b> — the process crashed after writing the INITIATED
 *       row (Pre-Phase B) but before Phase C could record the outcome.  The log is marked FAILED
 *       and the attempt is reset to {@code SCHEDULED} so the next normal processing cycle
 *       re-tries it with a fresh PI and idempotency key.
 *
 *       <p><b>Double-charge risk</b>: in the rare case where the original gateway call
 *       succeeded but the outcome was never persisted, resetting to SCHEDULED may cause a new
 *       charge on the next cycle.  Production deployments should add a gateway PI-status query
 *       before resetting to eliminate this risk.</p></li>
 *
 *   <li><b>Stale IN_PROGRESS attempt with no PI</b> — the process crashed after the selection
 *       tx marked the attempt {@code IN_PROGRESS} but before Phase A could create the PI.
 *       No gateway call was ever made, so resetting to {@code SCHEDULED} is safe.</li>
 * </ol>
 *
 * <h3>Concurrency safety</h3>
 * <p>Each reset runs in its own {@code REQUIRES_NEW} transaction.  Before applying any
 * mutation, the entity is re-loaded from the DB and its current state is re-validated.
 * If another node resolved the item concurrently, the fresh load will show a terminal or
 * non-IN_PROGRESS state and the reset is silently skipped.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DunningRecoveryService {

    /** INITIATED logs older than this many minutes are considered stuck. */
    static final int STALE_INITIATED_MINUTES  = 10;

    /** IN_PROGRESS+null-pi attempts older than this many minutes are considered stuck. */
    static final int STALE_IN_PROGRESS_MINUTES = 15;

    // Reason codes emitted with recovery metrics for per-path observability.
    static final String REASON_STALE_INITIATED_NO_FRESH_MATCH = "stale_initiated_no_fresh_match";
    static final String REASON_STALE_IN_PROGRESS_NO_LOG       = "stale_in_progress_no_log";
    static final String REASON_SKIPPED_ALREADY_RESOLVED       = "skipped_already_resolved";

    private final DunningAttemptRepository      dunningAttemptRepository;
    private final DunningExecutionLogRepository executionLogRepository;
    private final PlatformTransactionManager    transactionManager;
    private final DunningMetrics                dunningMetrics;

    // ── Public entry point ────────────────────────────────────────────────────

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recoverAll() {
        recoverStaleInitiated();
        resetStaleInProgress();
        resetStaleV2InProgress();
    }

    // ── Scenario 1: stale INITIATED execution logs ────────────────────────────

    /**
     * Marks stale INITIATED execution logs as FAILED and resets the corresponding
     * attempt to SCHEDULED so the next normal cycle re-processes it.
     */
    void recoverStaleInitiated() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(STALE_INITIATED_MINUTES);
        List<DunningExecutionLog> stale = executionLogRepository
                .findByStateAndUpdatedAtBefore(ExecutionState.INITIATED, threshold);

        if (stale.isEmpty()) {
            log.debug("Recovery: no stale INITIATED execution log(s) found");
            return;
        }
        log.warn("Recovery: found {} stale INITIATED execution log(s) older than {} min — resetting",
                stale.size(), STALE_INITIATED_MINUTES);

        for (DunningExecutionLog execLog : stale) {
            try {
                resetInitiatedLog(execLog);
            } catch (Exception e) {
                log.error("Recovery: failed to reset stale INITIATED log {}: {}",
                        execLog.getId(), e.getMessage(), e);
            }
        }
    }

    // ── Scenario 2: stale IN_PROGRESS attempts with no PI ─────────────────────

    /**
     * Resets V1 attempts that are stuck IN_PROGRESS with no live node holding them.
     *
     * <p>Two recovery paths are merged and deduplicated:
     * <ol>
     *   <li><b>Null-PI stale</b> — IN_PROGRESS with no PI, older than
     *       {@link #STALE_IN_PROGRESS_MINUTES}.  Phase A crashed before creating the PI;
     *       no gateway call was ever made.</li>
     *   <li><b>Lease-expired</b> — IN_PROGRESS with an expired {@code lease_expires_at}.
     *       The node that claimed this attempt died after Phase A but before Phase C.
     *       If an execution log exists, {@code recoverStaleInitiated} handles it; otherwise
     *       (crash between Phase A and Pre-B), this path resets the attempt safely.</li>
     * </ol>
     */
    void resetStaleInProgress() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(STALE_IN_PROGRESS_MINUTES);
        LocalDateTime now       = LocalDateTime.now();

        List<DunningAttempt> staleNoPi      = dunningAttemptRepository
                .findStaleInProgressV1Attempts(threshold);
        List<DunningAttempt> leaseExpired   = dunningAttemptRepository
                .findLeaseExpiredV1Attempts(now);

        // Merge, deduplicate by ID (staleNoPi takes precedence on conflict)
        Map<Long, DunningAttempt> merged = new LinkedHashMap<>();
        staleNoPi.forEach(a -> merged.put(a.getId(), a));
        leaseExpired.forEach(a -> merged.putIfAbsent(a.getId(), a));
        List<DunningAttempt> stale = new ArrayList<>(merged.values());

        if (stale.isEmpty()) {
            log.debug("Recovery: no stale IN_PROGRESS V1 attempt(s) found");
            return;
        }
        log.warn("Recovery: found {} stale IN_PROGRESS V1 attempt(s) (null-pi={} lease-expired={}) — resetting",
                stale.size(), staleNoPi.size(), leaseExpired.size());

        for (DunningAttempt attempt : stale) {
            try {
                resetToScheduled(attempt);
            } catch (Exception e) {
                log.error("Recovery: failed to reset stale IN_PROGRESS attempt {}: {}",
                        attempt.getId(), e.getMessage(), e);
            }
        }
    }

    // ── Scenario 3: stale V2 IN_PROGRESS attempts ────────────────────────────

    /**
     * Recovers V2 attempts stuck in {@code IN_PROGRESS} due to node crashes.
     *
     * <p>V2 recovery mirrors V1 logic but targets policy-driven (V2) attempts.
     * Two paths:
     * <ul>
     *   <li><b>Null-PI stale</b> — Phase A crashed before persisting the PI; no
     *       gateway call was made, safe to reset to SCHEDULED.</li>
     *   <li><b>Lease-expired + piId</b> — Phase A completed but the node died before
     *       Phase B/C.  If no execution log exists the gateway was never called; reset
     *       to SCHEDULED.  If an execution log exists (INITIATED state), the existing
     *       {@link #recoverStaleInitiated()} path handles it and marks the attempt FAILED
     *       due to double-charge risk — skip here.</li>
     * </ul>
     */
    void resetStaleV2InProgress() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(STALE_IN_PROGRESS_MINUTES);
        LocalDateTime now       = LocalDateTime.now();

        List<DunningAttempt> staleNoPi    = dunningAttemptRepository.findStaleInProgressV2Attempts(threshold);
        List<DunningAttempt> leaseExpired = dunningAttemptRepository.findLeaseExpiredV2Attempts(now);

        Map<Long, DunningAttempt> merged = new LinkedHashMap<>();
        staleNoPi.forEach(a -> merged.put(a.getId(), a));
        leaseExpired.forEach(a -> merged.putIfAbsent(a.getId(), a));
        List<DunningAttempt> stale = new ArrayList<>(merged.values());

        if (stale.isEmpty()) {
            log.debug("Recovery: no stale IN_PROGRESS V2 attempt(s) found");
            return;
        }
        log.warn("Recovery: found {} stale IN_PROGRESS V2 attempt(s) (null-pi={} lease-expired={}) — resetting",
                stale.size(), staleNoPi.size(), leaseExpired.size());

        for (DunningAttempt attempt : stale) {
            try {
                resetToScheduled(attempt);
            } catch (Exception e) {
                log.error("Recovery: failed to reset stale V2 IN_PROGRESS attempt {}: {}",
                        attempt.getId(), e.getMessage(), e);
            }
        }
    }

    // ── Internal reset helpers ────────────────────────────────────────────────

    private void resetInitiatedLog(DunningExecutionLog execLog) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.execute(status -> {
            // Re-load to guard against concurrent resolution by a live processing node.
            DunningExecutionLog fresh = executionLogRepository.findById(execLog.getId()).orElse(null);
            if (fresh == null || fresh.getState() != ExecutionState.INITIATED) {
                log.debug("Recovery: execution log {} already resolved — skipping [reason={}]",
                        execLog.getId(), REASON_SKIPPED_ALREADY_RESOLVED);
                dunningMetrics.incrementRecoveryLogFixed(REASON_SKIPPED_ALREADY_RESOLVED);
                return null;
            }

            fresh.setState(ExecutionState.FAILED);
            executionLogRepository.save(fresh);
            dunningMetrics.incrementRecoveryLogFixed(REASON_STALE_INITIATED_NO_FRESH_MATCH);
            log.info("Recovery: marked stale INITIATED log {} as FAILED (attempt {}) [reason={}]",
                    fresh.getId(), fresh.getAttemptId(), REASON_STALE_INITIATED_NO_FRESH_MATCH);

            dunningAttemptRepository.findById(fresh.getAttemptId()).ifPresent(attempt -> {
                if (attempt.getStatus() == DunningAttempt.DunningStatus.IN_PROGRESS) {
                    if (attempt.getPiId() != null) {
                        // Phase A completed (PI was created and piId persisted) and Phase B
                        // was attempted (execution log in INITIATED).  We do not know whether
                        // the gateway charged the customer.  Resetting to SCHEDULED here risks
                        // a double charge on the next cycle.  Mark the attempt FAILED instead
                        // and require a human operator (or reconciliation job) to verify the
                        // gateway PI state before re-scheduling.
                        attempt.setStatus(DunningAttempt.DunningStatus.FAILED);
                        attempt.setLastError(
                                "RECOVERY_DOUBLE_CHARGE_RISK: stale INITIATED execution log for piId="
                                + attempt.getPiId()
                                + ". Gateway charge outcome is unknown. "
                                + "Verify gateway PI status before re-scheduling.");
                        dunningAttemptRepository.save(attempt);
                        dunningMetrics.incrementRecoveryAttemptReset("double_charge_risk_halted");
                        log.error("CRITICAL: Recovery halted for attempt {} — piId={} is set on a stale " +
                                "INITIATED log, gateway charge outcome unknown. Manual resolution required. " +
                                "Log={} [reason=double_charge_risk_halted]",
                                attempt.getId(), attempt.getPiId(), fresh.getId());
                    } else {
                        // piId is null: Phase A had not yet persisted the PI, so no gateway call
                        // was ever made.  Safe to reset to SCHEDULED.
                        attempt.setStatus(DunningAttempt.DunningStatus.SCHEDULED);
                        attempt.setPiId(null);
                        dunningAttemptRepository.save(attempt);
                        dunningMetrics.incrementRecoveryAttemptReset(REASON_STALE_INITIATED_NO_FRESH_MATCH);
                        log.info("Recovery: reset attempt {} to SCHEDULED (stale INITIATED log {}, no piId) [reason={}]",
                                attempt.getId(), fresh.getId(), REASON_STALE_INITIATED_NO_FRESH_MATCH);
                    }
                }
            });
            return null;
        });
    }

    private void resetToScheduled(DunningAttempt attempt) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.execute(status -> {
            // Guard: if an execution log exists, Phase B was attempted — skip this recovery path.
            // The stale-INITIATED recovery above handles that case.
            List<DunningExecutionLog> logs = executionLogRepository.findByAttemptId(attempt.getId());
            if (!logs.isEmpty()) {
                log.debug("Recovery: attempt {} has execution log(s) — skipping IN_PROGRESS reset [reason={}]",
                        attempt.getId(), REASON_SKIPPED_ALREADY_RESOLVED);
                dunningMetrics.incrementRecoveryAttemptReset(REASON_SKIPPED_ALREADY_RESOLVED);
                return null;
            }

            // Re-load to guard against concurrent resolution.
            DunningAttempt fresh = dunningAttemptRepository.findById(attempt.getId()).orElse(null);
            if (fresh == null || fresh.getStatus() != DunningAttempt.DunningStatus.IN_PROGRESS) {
                log.debug("Recovery: attempt {} state changed since recovery scan — skipping [reason={}]",
                        attempt.getId(), REASON_SKIPPED_ALREADY_RESOLVED);
                dunningMetrics.incrementRecoveryAttemptReset(REASON_SKIPPED_ALREADY_RESOLVED);
                return null;
            }

            // If piId is set but the lease is still valid, a live node is actively processing —
            // do not disturb it.  Lease-expired + piId + no log means crash between Phase A
            // and Pre-B; no gateway call was made, safe to reset.
            if (fresh.getPiId() != null) {
                boolean leaseExpired = fresh.getLeaseExpiresAt() != null
                        && fresh.getLeaseExpiresAt().isBefore(LocalDateTime.now());
                if (!leaseExpired) {
                    log.debug("Recovery: attempt {} has piId and valid lease — active node, skipping [reason={}]",
                            fresh.getId(), REASON_SKIPPED_ALREADY_RESOLVED);
                    dunningMetrics.incrementRecoveryAttemptReset(REASON_SKIPPED_ALREADY_RESOLVED);
                    return null;
                }
                // Expired lease + piId + no log: Phase A completed but node died before Pre-B.
                // No gateway call was made — reset is safe.
            }

            fresh.setStatus(DunningAttempt.DunningStatus.SCHEDULED);
            fresh.setPiId(null);             // force fresh PI creation on next cycle
            fresh.setLeaseExpiresAt(null);   // clear expired lease
            dunningAttemptRepository.save(fresh);
            dunningMetrics.incrementRecoveryAttemptReset(REASON_STALE_IN_PROGRESS_NO_LOG);
            log.info("Recovery: reset stale IN_PROGRESS attempt {} to SCHEDULED [reason={}]",
                    fresh.getId(), REASON_STALE_IN_PROGRESS_NO_LOG);
            return null;
        });
    }
}
