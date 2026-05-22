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

@Component
@RequiredArgsConstructor
@Slf4j
public class TableRetentionScheduler {

    private static final String SCHEDULER_NAME = "table-retention";

    private final TableRetentionService      retentionService;
    private final SchedulerLockService       schedulerLockService;
    private final PrimaryOnlySchedulerGuard  primaryOnlySchedulerGuard;
    private final SchedulerMetrics           schedulerMetrics;

    @Value("${app.retention.outbox-days:30}")
    private int outboxRetentionDays;

    @Scheduled(cron = "0 30 2 * * SUN")
    @Transactional
    @WorkloadBound(WorkloadType.SCHEDULER)
    public void runRetention() {
        if (!primaryOnlySchedulerGuard.canRunScheduler(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            return;
        }
        if (!schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)) {
            schedulerMetrics.recordSkip(SCHEDULER_NAME);
            log.debug("[{}] advisory lock not acquired — another node is running", SCHEDULER_NAME);
            return;
        }

        log.info("[{}] starting table retention run", SCHEDULER_NAME);
        schedulerMetrics.run(SCHEDULER_NAME, () -> {
            LocalDateTime outboxCutoff      = LocalDateTime.now().minusDays(outboxRetentionDays);
            LocalDateTime idempotencyCutoff = LocalDateTime.now();

            int outboxDeleted      = retentionService.purgeOldOutboxEvents(outboxCutoff);
            int idempotencyDeleted = retentionService.purgeExpiredIdempotencyKeys(idempotencyCutoff);

            log.info("[{}] retention complete — outbox={} rows, idempotency={} rows",
                    SCHEDULER_NAME, outboxDeleted, idempotencyDeleted);
        });
    }
}
