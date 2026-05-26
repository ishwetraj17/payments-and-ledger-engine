package com.firstclub.outbox.scheduler;

import com.firstclub.outbox.cdc.DualDeliveryCoordinator;
import com.firstclub.outbox.service.OutboxService;
import com.firstclub.outbox.throughput.AdaptiveOutboxBatchSizer;
import com.firstclub.outbox.throughput.OutboxThroughputMetrics;
import com.firstclub.platform.datasource.WorkloadContext;
import com.firstclub.platform.datasource.WorkloadType;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Scheduled job that drives the transactional outbox delivery loop.
 *
 * <p>Every 30 seconds the poller:
 * <ol>
 *   <li>Locks a batch of NEW and due {@code outbox_events} rows (marks them
 *       PROCESSING in a single transaction).</li>
 *   <li>Processes each event in its own {@code REQUIRES_NEW} transaction so
 *       that a single handler failure never affects the rest of the batch.</li>
 * </ol>
 *
 * <p>Batch size is governed by {@link AdaptiveOutboxBatchSizer} — it grows
 * when the queue is deep and shrinks when the queue is draining.
 *
 * <p>When {@code app.outbox.delivery.mode=KAFKA_ONLY} the polling path is
 * disabled entirely via {@link DualDeliveryCoordinator#shouldPollerProcess()}.
 * In DUAL mode both poller and Kafka consumer run concurrently; downstream
 * handlers must be idempotent.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxPoller {

    private final OutboxService           outboxService;
    private final AdaptiveOutboxBatchSizer batchSizer;
    private final OutboxThroughputMetrics  throughputMetrics;

    /** Optional — null when CDC package is not on classpath (rare). Package-private for testing. */
    @Autowired(required = false)
    DualDeliveryCoordinator dualDeliveryCoordinator;

    @Scheduled(fixedRate = 30_000, initialDelay = 10_000)
    public void poll() {
        if (dualDeliveryCoordinator != null && !dualDeliveryCoordinator.shouldPollerProcess()) {
            log.debug("[OUTBOX-POLLER] Skipping — delivery mode is KAFKA_ONLY");
            return;
        }
        try (var ctx = WorkloadContext.with(WorkloadType.OUTBOX)) {
            doPoll();
        }
    }

    private void doPoll() {
        throughputMetrics.getPollsTotal().increment();
        throughputMetrics.refreshSnapshots();

        int batchSize = batchSizer.currentBatch();
        Timer.Sample sample = Timer.start(throughputMetrics.getMeterRegistry());

        List<Long> ids = outboxService.lockDueEvents(batchSize);

        if (ids.isEmpty()) {
            sample.stop(throughputMetrics.getPollDuration());
            batchSizer.recordPollResult(0);
            return;
        }

        log.debug("OutboxPoller: processing {} event(s) (batchSize={})", ids.size(), batchSize);

        for (Long id : ids) {
            try {
                outboxService.processSingleEvent(id);
                throughputMetrics.getItemsDispatched().increment();
                if (dualDeliveryCoordinator != null) {
                    dualDeliveryCoordinator.recordPollerDelivery();
                }
            } catch (Exception e) {
                // processSingleEvent has its own transaction and error handling;
                // this outer catch is a safety net for unexpected infrastructure failures.
                log.error("Unexpected error dispatching outbox event {}", id, e);
            }
        }

        sample.stop(throughputMetrics.getPollDuration());
        batchSizer.recordPollResult(ids.size());
    }

    /**
     * Runs every 5 minutes to recover outbox events that are stuck in PROCESSING
     * state (e.g. because the JVM crashed mid-processing).  Such events are reset
     * to NEW so the next poll cycle can re-acquire them.
     *
     * <p>Uses a 60-second initial delay so it doesn't fire at the same moment as
     * the main poll on application startup.
     */
    @Scheduled(fixedRate = 300_000, initialDelay = 60_000)
    public void recoverStaleLeases() {
        try (var ctx = WorkloadContext.with(WorkloadType.OUTBOX)) {
            doRecoverStaleLeases();
        }
    }

    private void doRecoverStaleLeases() {
        try {
            int recovered = outboxService.recoverStaleLeases();
            if (recovered > 0) {
                log.info("OutboxPoller: stale lease recovery reset {} event(s) to NEW", recovered);
            }
        } catch (Exception e) {
            log.error("OutboxPoller: stale lease recovery failed unexpectedly", e);
        }
    }
}
