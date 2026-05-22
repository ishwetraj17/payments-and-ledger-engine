package com.firstclub.outbox.throughput;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dynamically adjusts the outbox poll batch size based on queue depth.
 *
 * <h3>Algorithm</h3>
 * <ul>
 *   <li>If the queue depth exceeds {@link #HIGH_WATER_MARK} rows, increase the
 *       batch size by {@link #STEP_SIZE} (up to {@link #MAX_BATCH}).</li>
 *   <li>If the most recent poll returned fewer rows than the current batch
 *       (queue drain signal), decrease by {@link #STEP_SIZE} (down to
 *       {@link #MIN_BATCH}).</li>
 *   <li>Caller reports the actual rows returned via {@link #recordPollResult}
 *       so the sizer can detect drain.</li>
 * </ul>
 *
 * <h3>Metric</h3>
 * Publishes {@code outbox.adaptive.batch.size} gauge so the current setting is
 * visible in dashboards without a code change.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdaptiveOutboxBatchSizer {

    public static final int MIN_BATCH       = 10;
    public static final int MAX_BATCH       = 200;
    public static final int DEFAULT_BATCH   = 50;
    public static final int STEP_SIZE       = 10;
    public static final int HIGH_WATER_MARK = 500;

    private final OutboxEventRepository outboxEventRepository;
    private final MeterRegistry         meterRegistry;

    private final AtomicInteger currentBatchSize = new AtomicInteger(DEFAULT_BATCH);

    @PostConstruct
    public void registerMetrics() {
        Gauge.builder("outbox.adaptive.batch.size", currentBatchSize, AtomicInteger::get)
                .description("Current adaptive poll batch size for the outbox poller")
                .register(meterRegistry);
    }

    /** Returns the batch size to use for the next poll. */
    public int currentBatch() {
        return currentBatchSize.get();
    }

    /**
     * Called after each poll with the actual number of rows returned.
     * Adjusts the batch size for the next poll.
     *
     * @param rowsReturned the number of events returned by the last poll
     */
    public void recordPollResult(int rowsReturned) {
        int current = currentBatchSize.get();

        long backlog = outboxEventRepository.countByStatus(OutboxEventStatus.NEW)
                     + outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING);

        if (backlog > HIGH_WATER_MARK && current < MAX_BATCH) {
            int next = Math.min(current + STEP_SIZE, MAX_BATCH);
            currentBatchSize.set(next);
            log.debug("AdaptiveBatch: backlog={} > HWM={}, increasing batch {} → {}",
                    backlog, HIGH_WATER_MARK, current, next);
        } else if (rowsReturned < current && current > MIN_BATCH) {
            int next = Math.max(current - STEP_SIZE, MIN_BATCH);
            currentBatchSize.set(next);
            log.debug("AdaptiveBatch: drain detected (returned={} < batch={}), reducing {} → {}",
                    rowsReturned, current, current, next);
        }
    }
}
