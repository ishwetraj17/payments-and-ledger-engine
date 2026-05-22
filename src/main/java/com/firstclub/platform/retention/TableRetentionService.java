package com.firstclub.platform.retention;

import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.platform.idempotency.IdempotencyKeyRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Keyset-cursor-based retention cleanup for high-growth tables.
 *
 * <h3>Safety contract</h3>
 * <ul>
 *   <li>Each batch is a separate, short transaction — no long-held table locks.</li>
 *   <li>All deletes are bounded: a hard limit ({@link #MAX_ROWS_PER_RUN}) caps
 *       the total rows removed in one scheduler invocation.</li>
 *   <li>Every delete targets only safe rows (DONE/FAILED outbox events; expired
 *       idempotency keys). No financial records are ever touched.</li>
 * </ul>
 *
 * <h3>Tables managed</h3>
 * <ol>
 *   <li>{@code outbox_events} — DONE/FAILED rows older than the retention
 *       window (default 30 days).  These events have been fully dispatched and
 *       are no longer needed for re-delivery.</li>
 *   <li>{@code idempotency_keys} — expired rows (past {@code expires_at}).
 *       Replaces the previous unbounded single-DELETE which could hold a
 *       long-duration lock on the table.</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TableRetentionService {

    public static final int BATCH_SIZE       = 500;
    public static final int MAX_ROWS_PER_RUN = 50_000;

    private final OutboxEventRepository   outboxEventRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final PlatformTransactionManager transactionManager;
    private final MeterRegistry            meterRegistry;

    private TransactionTemplate writeTx;
    private Counter outboxRowsDeleted;
    private Counter idempotencyRowsDeleted;

    @PostConstruct
    public void init() {
        writeTx = new TransactionTemplate(transactionManager);
        writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        outboxRowsDeleted = Counter.builder("retention.outbox.rows.deleted.total")
                .description("Total outbox_events rows deleted by the retention job")
                .register(meterRegistry);

        idempotencyRowsDeleted = Counter.builder("retention.idempotency.rows.deleted.total")
                .description("Total idempotency_keys rows deleted by the retention job")
                .register(meterRegistry);
    }

    /**
     * Purges DONE and FAILED outbox events created before {@code cutoff}.
     * Uses a keyset cursor on {@code id} to avoid OFFSET drift and keep each
     * delete transaction short.
     *
     * @param cutoff    delete rows with {@code created_at < cutoff}
     * @return total rows deleted this run
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int purgeOldOutboxEvents(LocalDateTime cutoff) {
        int totalDeleted = 0;
        long afterId = 0L;

        while (totalDeleted < MAX_ROWS_PER_RUN) {
            final long cursor = afterId;
            List<Long> ids = outboxEventRepository.findDoneOrFailedIdsOlderThan(
                    cutoff, cursor, BATCH_SIZE);
            if (ids.isEmpty()) break;

            final int[] batchDeleted = {0};
            writeTx.executeWithoutResult(s -> {
                batchDeleted[0] = outboxEventRepository.deleteByIdIn(ids);
            });
            totalDeleted += batchDeleted[0];
            outboxRowsDeleted.increment(batchDeleted[0]);
            afterId = ids.get(ids.size() - 1);

            if (ids.size() < BATCH_SIZE) break;
        }

        if (totalDeleted > 0) {
            log.info("TableRetention: deleted {} outbox_events rows (cutoff={})", totalDeleted, cutoff);
        }
        return totalDeleted;
    }

    /**
     * Purges expired idempotency key records (past their TTL).
     * Uses a keyset cursor on the composite {@code key} column.
     *
     * @param cutoff delete rows with {@code expires_at < cutoff}
     * @return total rows deleted this run
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int purgeExpiredIdempotencyKeys(LocalDateTime cutoff) {
        int totalDeleted = 0;
        String afterKey = "";

        while (totalDeleted < MAX_ROWS_PER_RUN) {
            final String cursor = afterKey;
            List<String> keys = idempotencyKeyRepository.findExpiredKeysBefore(cutoff, cursor, BATCH_SIZE);
            if (keys.isEmpty()) break;

            final int[] batchDeleted = {0};
            writeTx.executeWithoutResult(s -> {
                batchDeleted[0] = idempotencyKeyRepository.deleteByKeyIn(keys);
            });
            totalDeleted += batchDeleted[0];
            idempotencyRowsDeleted.increment(batchDeleted[0]);
            afterKey = keys.get(keys.size() - 1);

            if (keys.size() < BATCH_SIZE) break;
        }

        if (totalDeleted > 0) {
            log.info("TableRetention: deleted {} idempotency_keys rows (cutoff={})", totalDeleted, cutoff);
        }
        return totalDeleted;
    }
}
