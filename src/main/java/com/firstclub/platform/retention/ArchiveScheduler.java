package com.firstclub.platform.retention;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * Quarterly scheduler that archives aged rows from high-volume tables and
 * records each run in {@code archival_runs} for operational visibility.
 *
 * <p>Runs 4× per year (1st of Jan, Apr, Jul, Oct at 03:00 AM).  The weekly
 * {@link TableRetentionScheduler} handles row-level purges; this scheduler
 * archives a longer historical window and records runs for audit.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class ArchiveScheduler {

    private static final String SCHEDULER_NAME = "table-archive";

    private final ArchiveService             archiveService;
    private final SchedulerLockService       schedulerLockService;
    private final PrimaryOnlySchedulerGuard  primaryOnlyGuard;
    private final SchedulerMetrics           schedulerMetrics;

    @Value("${app.retention.archive-outbox-days:90}")
    private int archiveOutboxDays;

    @Scheduled(cron = "0 0 3 1 1,4,7,10 *")
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void runArchive() {
        if (!primaryOnlyGuard.canRunScheduler(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            log.debug("[{}] advisory lock not acquired — skipping", SCHEDULER_NAME);
            return;
        }

        log.info("[{}] quarterly archive run starting", SCHEDULER_NAME);
        schedulerMetrics.run(SCHEDULER_NAME, () -> {
            LocalDateTime outboxCutoff      = LocalDateTime.now().minusDays(archiveOutboxDays);
            LocalDateTime idempotencyCutoff = LocalDateTime.now();

            int outboxRows      = archiveService.archiveOutboxEvents(outboxCutoff);
            int idempotencyRows = archiveService.archiveIdempotencyKeys(idempotencyCutoff);

            log.info("[{}] archive complete — outbox={} rows idempotency={} rows",
                    SCHEDULER_NAME, outboxRows, idempotencyRows);
        });
    }
}
