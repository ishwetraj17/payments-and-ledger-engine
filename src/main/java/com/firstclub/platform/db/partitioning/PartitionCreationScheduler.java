package com.firstclub.platform.db.partitioning;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Runs on the 1st of every month at 01:00 AM to pre-create the next two
 * monthly partitions across all four managed tables.
 *
 * <p>Running on the 1st means partitions are ready well before the
 * transition at the start of the following month — there is no window
 * where incoming rows have no matching partition.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PartitionCreationScheduler {

    private static final String SCHEDULER_NAME = "partition-creation";

    private final PartitionMaintenanceService maintenanceService;
    private final SchedulerLockService        schedulerLockService;
    private final PrimaryOnlySchedulerGuard   primaryOnlyGuard;

    @Scheduled(cron = "0 0 1 1 * *")
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void run() {
        if (!primaryOnlyGuard.canRunScheduler(SCHEDULER_NAME)) return;
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            log.debug("[{}] advisory lock not acquired — skipping", SCHEDULER_NAME);
            return;
        }
        log.info("[{}] ensuring upcoming partitions", SCHEDULER_NAME);
        maintenanceService.ensureUpcomingPartitions();
        log.info("[{}] complete. partition counts={}", SCHEDULER_NAME,
                maintenanceService.partitionCountSnapshot());
    }
}
