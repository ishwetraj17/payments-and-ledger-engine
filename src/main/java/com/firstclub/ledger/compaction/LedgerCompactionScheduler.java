package com.firstclub.ledger.compaction;

import com.firstclub.ledger.repository.LedgerBalanceSnapshotRepository;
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

import java.util.List;

/**
 * Periodically runs ledger balance compaction across all accounts in keyset batches.
 *
 * <p>Processes {@code app.ledger.compaction.batch-size} accounts per run,
 * paginating via OFFSET within the run (bounded by a max of
 * {@code app.ledger.compaction.max-accounts-per-run}).
 *
 * <p>Cluster-safe: {@link PrimaryOnlySchedulerGuard} + {@link SchedulerLockService}
 * ensure only one pod runs compaction at a time.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LedgerCompactionScheduler {

    private static final String SCHEDULER_NAME = "ledger-compaction";

    private final LedgerCompactionService          compactionService;
    private final LedgerBalanceSnapshotRepository  snapshotRepository;
    private final PrimaryOnlySchedulerGuard        primaryOnlyGuard;
    private final SchedulerLockService             schedulerLockService;
    private final SchedulerMetrics                 schedulerMetrics;

    @Value("${app.ledger.compaction.batch-size:100}")
    int batchSize = 100;

    @Value("${app.ledger.compaction.max-accounts-per-run:1000}")
    int maxAccountsPerRun = 1000;

    @Scheduled(cron = "0 30 2 * * *")
    @Transactional(readOnly = true)
    @WorkloadBound(WorkloadType.RECONCILIATION)
    public void runCompaction() {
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
            int processed = 0;
            int offset = 0;

            while (offset < maxAccountsPerRun) {
                List<Long> accountIds = snapshotRepository.findDistinctAccountIds(batchSize, offset);
                if (accountIds.isEmpty()) break;

                for (Long accountId : accountIds) {
                    try {
                        compactionService.compactAccount(accountId);
                        processed++;
                    } catch (Exception e) {
                        log.warn("[{}] Compaction failed for account={}: {}", SCHEDULER_NAME, accountId, e.getMessage());
                    }
                }

                offset += batchSize;
            }

            log.info("[{}] compaction run complete — {} account(s) processed", SCHEDULER_NAME, processed);
        });
    }
}
