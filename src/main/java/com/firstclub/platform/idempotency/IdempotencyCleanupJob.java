package com.firstclub.platform.idempotency;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.retention.TableRetentionService;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Nightly job that removes expired idempotency keys from the database.
 *
 * <p>Cluster-safe: uses {@link PrimaryOnlySchedulerGuard} + {@link SchedulerLockService}
 * to ensure only one pod runs this job per cron fire.  Without the lock, every pod
 * would attempt concurrent batch deletes against the same rows.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class IdempotencyCleanupJob {

    private static final String SCHEDULER_NAME = "idempotency-expiry-cleanup";

    private final TableRetentionService    retentionService;
    private final PrimaryOnlySchedulerGuard primaryOnlyGuard;
    private final SchedulerLockService     schedulerLockService;
    private final SchedulerMetrics         schedulerMetrics;

    @Scheduled(cron = "0 0 3 * * *")
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void deleteExpiredKeys() {
        if (!primaryOnlyGuard.canRunScheduler(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            log.debug("[{}] advisory lock not acquired — skipping", SCHEDULER_NAME);
            return;
        }

        schedulerMetrics.run(SCHEDULER_NAME, () -> {
            LocalDateTime now = LocalDateTime.now();
            log.info("[{}] running idempotency expiry cleanup at {}", SCHEDULER_NAME, now);
            int deleted = retentionService.purgeExpiredIdempotencyKeys(now);
            log.info("[{}] complete — {} expired record(s) removed", SCHEDULER_NAME, deleted);
        });
    }
}
