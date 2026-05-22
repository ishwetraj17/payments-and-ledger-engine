package com.firstclub.risk.scheduler;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import com.firstclub.risk.review.ManualReviewEscalationService;
import com.firstclub.risk.scoring.RiskScoreDecayService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scheduled maintenance jobs for the risk sub-system.
 *
 * <ul>
 *   <li>Every 30 minutes: escalate manual-review cases that have breached their SLA deadline.</li>
 *   <li>Daily at 02:00: refresh {@code decayed_score} on all scored risk events.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RiskMaintenanceScheduler {

    private static final String SCHEDULER_NAME_ESCALATION = "risk-escalation";
    private static final String SCHEDULER_NAME_DECAY      = "risk-score-decay";

    private final ManualReviewEscalationService escalationService;
    private final RiskScoreDecayService         decayService;
    private final SchedulerLockService          schedulerLockService;
    private final PrimaryOnlySchedulerGuard     primaryOnlySchedulerGuard;

    /**
     * Auto-escalates any manual-review cases whose {@code slaDueAt} has passed and
     * whose status is still {@code OPEN}. Runs every 30 minutes so SLA breaches are
     * caught within half an hour of expiry.
     */
    @Scheduled(fixedRate = 1_800_000)
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void escalateOverdueReviewCases() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME_ESCALATION)) {
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME_ESCALATION)) {
            log.debug("[{}] advisory lock not acquired — another node is running this batch", SCHEDULER_NAME_ESCALATION);
            return;
        }
        int escalated = escalationService.escalateOverdueCases();
        if (escalated > 0) {
            log.info("[RiskMaintenance] Escalated {} SLA-overdue manual-review case(s)", escalated);
        }
    }

    /**
     * Refreshes the {@code decayed_score} column for every risk event that carries a
     * {@code baseScore}. Runs nightly at 02:00.
     *
     * <p>Thin coordinator: acquires the advisory xact lock, then delegates to
     * {@link RiskScoreDecayService#refreshAllInChunks()} which processes events in
     * bounded chunks of 500, each in its own short transaction. No single transaction
     * loads the full risk_events table.
     */
    @Scheduled(cron = "0 0 2 * * *")
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void refreshDecayedScores() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME_DECAY)) {
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME_DECAY)) {
            log.debug("[{}] advisory lock not acquired — another node is running this batch", SCHEDULER_NAME_DECAY);
            return;
        }
        decayService.refreshAllInChunks();
    }
}
