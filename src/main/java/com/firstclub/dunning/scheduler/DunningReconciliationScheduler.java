package com.firstclub.dunning.scheduler;

import com.firstclub.dunning.service.DunningReconciliationService;
import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Hourly reconciliation job that detects and repairs eventual-consistency gaps between
 * {@code dunning_attempts} and {@code dunning_execution_log}.
 *
 * <p>Runs 3 minutes after application start (so the normal dunning scheduler has
 * had a chance to process the current batch) and then every 60 minutes.
 * The advisory lock ensures only one node runs reconciliation at a time.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DunningReconciliationScheduler {

    private static final String SCHEDULER_NAME = "dunning-reconciliation";

    private final DunningReconciliationService reconciliationService;
    private final SchedulerLockService         schedulerLockService;
    private final PrimaryOnlySchedulerGuard    primaryOnlySchedulerGuard;
    private final SchedulerMetrics             schedulerMetrics;

    /** Every 60 minutes; initial delay 3 minutes. */
    @Scheduled(fixedRate = 3_600_000, initialDelay = 180_000)
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void runReconciliation() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            log.debug("[{}] advisory lock not acquired — another node is running this batch",
                    SCHEDULER_NAME);
            return;
        }
        schedulerMetrics.run(SCHEDULER_NAME, () -> {
            log.info("[{}] Scheduler tick — reconciling dunning attempt / execution log consistency",
                    SCHEDULER_NAME);
            DunningReconciliationService.ReconciliationResult result = reconciliationService.reconcile();
            log.info("[{}] Reconciliation complete: fixed={} dangerous={} skipped={}",
                    SCHEDULER_NAME, result.fixed(), result.dangerous(), result.skipped());
        });
    }
}
