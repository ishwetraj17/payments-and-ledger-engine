package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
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
import java.util.List;

/**
 * Reconciliation service for eventual consistency between {@code dunning_attempts}
 * and {@code dunning_execution_log}.
 *
 * <h3>Invariant protected</h3>
 * <p>Every terminal dunning attempt ({@code SUCCESS} or {@code FAILED}) must have a
 * matching terminal execution log ({@code SUCCESS} or {@code FAILED} respectively).
 * Under normal operation the three-phase protocol guarantees this.  Under JVM crashes,
 * network partitions, or extended GC pauses, brief divergence is possible.  This service
 * detects and repairs at-rest mismatches, closing the eventual-consistency gap.
 *
 * <h3>Mismatch types and repair policy</h3>
 * <ol>
 *   <li><b>Attempt=SUCCESS, log=non-SUCCESS</b> — Phase C wrote the attempt outcome but
 *       crashed before or during the log update.  Safe fix: advance the log to
 *       {@code SUCCESS}.  No money movement risk because the attempt already succeeded.</li>
 *   <li><b>Attempt=FAILED, log=SUCCESS</b> — Contradictory state: the log says the gateway
 *       captured funds but the attempt shows failure.  <b>DANGEROUS — never auto-correct.</b>
 *       Log at ERROR with full context and emit an anomaly metric for manual investigation.</li>
 *   <li><b>Attempt=IN_PROGRESS, log=terminal (SUCCESS or FAILED)</b> — Phase C committed the
 *       execution log but crashed before updating the attempt status.  Safe fix: advance
 *       the attempt to the terminal state from the log.</li>
 * </ol>
 *
 * <h3>Concurrency safety</h3>
 * <p>Each repair runs in its own {@code REQUIRES_NEW} transaction.  Before applying any
 * mutation, both entities are re-loaded from the DB and their states re-validated.
 * If the states now match (resolved by a live node between the scan and the fix),
 * the fix is silently skipped.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DunningReconciliationService {

    /** Scan window: look back this many hours for recently modified attempts. */
    static final int SCAN_WINDOW_HOURS = 2;

    /** Maximum attempts inspected per reconciliation run. */
    static final int SCAN_LIMIT = 500;

    static final String REASON_ATTEMPT_SUCCESS_LOG_INITIATED  = "attempt_success_log_initiated";
    static final String REASON_ATTEMPT_SUCCESS_LOG_FAILED     = "attempt_success_log_failed";
    static final String REASON_ATTEMPT_IN_PROGRESS_LOG_TERMINAL = "attempt_in_progress_log_terminal";
    static final String REASON_DANGEROUS_ATTEMPT_FAILED_LOG_SUCCESS = "dangerous_attempt_failed_log_success";
    static final String REASON_NO_LOG_FOUND                   = "no_log_found";
    static final String REASON_SKIPPED_CONSISTENT             = "consistent";

    private final DunningAttemptRepository      dunningAttemptRepository;
    private final DunningExecutionLogRepository executionLogRepository;
    private final PlatformTransactionManager    transactionManager;
    private final DunningMetrics                dunningMetrics;
    private final DunningAlertService           dunningAlertService;

    /**
     * Result of a single reconciliation run.
     *
     * @param fixed     number of mismatches corrected
     * @param dangerous number of DANGEROUS mismatches found (never auto-corrected)
     * @param skipped   number of attempts that were already consistent
     */
    public record ReconciliationResult(int fixed, int dangerous, int skipped) {}

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ReconciliationResult reconcile() {
        LocalDateTime since = LocalDateTime.now().minusHours(SCAN_WINDOW_HOURS);
        List<DunningAttempt> candidates = dunningAttemptRepository
                .findRecentV1AttemptsForReconciliation(since, SCAN_LIMIT);

        if (candidates.isEmpty()) {
            log.debug("Reconciliation: no recent V1 attempts found in the last {} hours", SCAN_WINDOW_HOURS);
            return new ReconciliationResult(0, 0, 0);
        }
        log.info("Reconciliation: scanning {} recent V1 attempt(s) for log consistency", candidates.size());

        int fixed = 0, dangerous = 0, skipped = 0;
        for (DunningAttempt attempt : candidates) {
            try {
                ReconciliationDecision decision = inspectAndFix(attempt);
                switch (decision) {
                    case FIXED     -> fixed++;
                    case DANGEROUS -> dangerous++;
                    case SKIPPED   -> skipped++;
                }
            } catch (Exception e) {
                log.error("Reconciliation: unexpected error for attempt {}: {}",
                        attempt.getId(), e.getMessage(), e);
            }
        }

        log.info("Reconciliation run complete: fixed={} dangerous={} skipped={}", fixed, dangerous, skipped);
        dunningMetrics.updateInFlightCount(0); // reset in-flight after batch
        dunningAlertService.evaluateAfterReconciliation(dangerous); // P5: alert on dangerous mismatches
        return new ReconciliationResult(fixed, dangerous, skipped);
    }

    private enum ReconciliationDecision { FIXED, DANGEROUS, SKIPPED }

    private ReconciliationDecision inspectAndFix(DunningAttempt attempt) {
        List<DunningExecutionLog> logs = executionLogRepository.findByAttemptId(attempt.getId());

        if (logs.isEmpty()) {
            if (attempt.getStatus() == DunningStatus.SCHEDULED) {
                return ReconciliationDecision.SKIPPED; // no log yet — attempt not yet processed
            }
            if (attempt.getStatus() == DunningStatus.IN_PROGRESS && attempt.getPiId() == null) {
                return ReconciliationDecision.SKIPPED; // Phase A not yet complete — no log expected
            }
            if (attempt.getStatus() == DunningStatus.SUCCESS || attempt.getStatus() == DunningStatus.FAILED) {
                // Terminal attempt with no log is an anomaly — execution log was never written
                log.warn("Reconciliation: attempt {} is {} but has no execution log [reason={}]",
                        attempt.getId(), attempt.getStatus(), REASON_NO_LOG_FOUND);
                dunningMetrics.incrementReconciliationAnomaly(REASON_NO_LOG_FOUND);
                return ReconciliationDecision.DANGEROUS;
            }
            return ReconciliationDecision.SKIPPED;
        }

        // Use the most recent log entry (multiple logs are anomalous but handled defensively)
        DunningExecutionLog mostRecent = logs.stream()
                .max((a, b) -> {
                    if (a.getUpdatedAt() == null) return -1;
                    if (b.getUpdatedAt() == null) return 1;
                    return a.getUpdatedAt().compareTo(b.getUpdatedAt());
                })
                .orElseThrow();

        DunningStatus attemptStatus = attempt.getStatus();
        ExecutionState logState = mostRecent.getState();

        // Already consistent
        if ((attemptStatus == DunningStatus.SUCCESS && logState == ExecutionState.SUCCESS)
                || (attemptStatus == DunningStatus.FAILED && logState == ExecutionState.FAILED)
                || (attemptStatus == DunningStatus.SCHEDULED)
                || (attemptStatus == DunningStatus.IN_PROGRESS && logState == ExecutionState.INITIATED)) {
            return ReconciliationDecision.SKIPPED;
        }

        // Type 1: attempt=SUCCESS, log=non-SUCCESS — safe to advance log
        if (attemptStatus == DunningStatus.SUCCESS && logState != ExecutionState.SUCCESS) {
            String reason = logState == ExecutionState.INITIATED
                    ? REASON_ATTEMPT_SUCCESS_LOG_INITIATED
                    : REASON_ATTEMPT_SUCCESS_LOG_FAILED;
            fixLogToMatchAttempt(attempt, mostRecent, ExecutionState.SUCCESS, reason);
            return ReconciliationDecision.FIXED;
        }

        // Type 2: attempt=FAILED, log=SUCCESS — DANGEROUS: log only, never auto-correct
        if (attemptStatus == DunningStatus.FAILED && logState == ExecutionState.SUCCESS) {
            log.error("Reconciliation: DANGEROUS mismatch — attempt {} is FAILED but log {} is SUCCESS. "
                    + "Manual investigation required. piId={} idempotencyKey={} [reason={}]",
                    attempt.getId(), mostRecent.getId(), mostRecent.getPiId(),
                    mostRecent.getIdempotencyKey(), REASON_DANGEROUS_ATTEMPT_FAILED_LOG_SUCCESS);
            dunningMetrics.incrementReconciliationAnomaly(REASON_DANGEROUS_ATTEMPT_FAILED_LOG_SUCCESS);
            return ReconciliationDecision.DANGEROUS;
        }

        // Type 3: attempt=IN_PROGRESS, log=terminal — Phase C committed log but crashed before attempt update
        if (attemptStatus == DunningStatus.IN_PROGRESS
                && (logState == ExecutionState.SUCCESS || logState == ExecutionState.FAILED)) {
            DunningStatus targetStatus = logState == ExecutionState.SUCCESS
                    ? DunningStatus.SUCCESS : DunningStatus.FAILED;
            fixAttemptToMatchLog(attempt, mostRecent, targetStatus, REASON_ATTEMPT_IN_PROGRESS_LOG_TERMINAL);
            return ReconciliationDecision.FIXED;
        }

        return ReconciliationDecision.SKIPPED;
    }

    private void fixLogToMatchAttempt(DunningAttempt attempt, DunningExecutionLog logEntry,
                                       ExecutionState targetState, String reason) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.execute(status -> {
            // Re-load both to guard against concurrent resolution
            DunningAttempt freshAttempt = dunningAttemptRepository
                    .findById(attempt.getId()).orElse(null);
            DunningExecutionLog freshLog = executionLogRepository
                    .findById(logEntry.getId()).orElse(null);

            if (freshAttempt == null || freshLog == null) {
                return null;
            }
            if (freshAttempt.getStatus() != DunningStatus.SUCCESS) {
                log.debug("Reconciliation: attempt {} no longer SUCCESS on re-load — skipping", attempt.getId());
                return null;
            }
            if (freshLog.getState() == targetState) {
                return null; // already fixed by a concurrent node
            }

            freshLog.setState(targetState);
            executionLogRepository.save(freshLog);
            dunningMetrics.incrementReconciliationFixed(reason);
            log.info("Reconciliation: advanced log {} from {} to {} for attempt {} [reason={}]",
                    freshLog.getId(), logEntry.getState(), targetState, attempt.getId(), reason);
            return null;
        });
    }

    private void fixAttemptToMatchLog(DunningAttempt attempt, DunningExecutionLog logEntry,
                                       DunningStatus targetStatus, String reason) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.execute(status -> {
            // Re-load both to guard against concurrent resolution
            DunningAttempt freshAttempt = dunningAttemptRepository
                    .findById(attempt.getId()).orElse(null);
            DunningExecutionLog freshLog = executionLogRepository
                    .findById(logEntry.getId()).orElse(null);

            if (freshAttempt == null || freshLog == null) {
                return null;
            }
            if (freshAttempt.getStatus() != DunningStatus.IN_PROGRESS) {
                log.debug("Reconciliation: attempt {} no longer IN_PROGRESS on re-load — skipping",
                        attempt.getId());
                return null;
            }
            if (freshLog.getState() != ExecutionState.SUCCESS && freshLog.getState() != ExecutionState.FAILED) {
                return null; // log state changed — skip
            }

            freshAttempt.setStatus(targetStatus);
            freshAttempt.setLeaseExpiresAt(null); // clear lease — no longer in-flight
            dunningAttemptRepository.save(freshAttempt);
            dunningMetrics.incrementReconciliationFixed(reason);
            log.info("Reconciliation: advanced attempt {} from IN_PROGRESS to {} based on log {} [reason={}]",
                    freshAttempt.getId(), targetStatus, freshLog.getId(), reason);
            return null;
        });
    }
}
