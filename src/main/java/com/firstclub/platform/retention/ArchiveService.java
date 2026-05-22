package com.firstclub.platform.retention;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;

/**
 * Orchestrates a retention run for a single table, writing an audit record
 * to {@code archival_runs} for every run regardless of outcome.
 *
 * <p>Delegates the actual row deletion to {@link TableRetentionService}.
 * The archival record is persisted in its own short transaction so it
 * survives failures in the deletion loop.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ArchiveService {

    private final TableRetentionService      retentionService;
    private final ArchiveRunRepository       archiveRunRepository;
    private final PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;

    @PostConstruct
    void init() {
        transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Purges DONE/FAILED outbox events older than {@code cutoff} and records
     * the run in {@code archival_runs}.
     *
     * @return number of rows deleted
     */
    public int archiveOutboxEvents(LocalDateTime cutoff) {
        return runArchival("outbox_events", cutoff,
                () -> retentionService.purgeOldOutboxEvents(cutoff));
    }

    /**
     * Purges expired idempotency keys and records the run.
     *
     * @return number of rows deleted
     */
    public int archiveIdempotencyKeys(LocalDateTime cutoff) {
        return runArchival("idempotency_keys", cutoff,
                () -> retentionService.purgeExpiredIdempotencyKeys(cutoff));
    }

    // ── internal ────────────────────────────────────────────────────────────────

    private int runArchival(String tableName, LocalDateTime cutoff, java.util.concurrent.Callable<Integer> task) {
        ArchiveRunEntity run = transactionTemplate.execute(tx -> {
            ArchiveRunEntity r = ArchiveRunEntity.startRun(tableName, cutoff);
            archiveRunRepository.save(r);
            return r;
        });

        if (run == null) {
            log.warn("[ARCHIVE] Could not persist start record for table={}", tableName);
            return 0;
        }

        int deleted = 0;
        try {
            deleted = task.call();
            final int finalDeleted = deleted;
            transactionTemplate.execute(tx -> {
                run.complete(finalDeleted);
                archiveRunRepository.save(run);
                return null;
            });
            log.info("[ARCHIVE] table={} rows={} completed", tableName, deleted);
        } catch (Exception e) {
            log.error("[ARCHIVE] table={} failed: {}", tableName, e.getMessage(), e);
            transactionTemplate.execute(tx -> {
                run.fail(e.getMessage());
                archiveRunRepository.save(run);
                return null;
            });
        }
        return deleted;
    }
}
