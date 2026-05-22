package com.firstclub.outbox.scheduler;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import com.firstclub.platform.datasource.WorkloadContext;
import com.firstclub.platform.datasource.WorkloadType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Detects stuck outbox events and emits Micrometer metrics for alerting.
 *
 * <p>Two metrics are published:
 * <ul>
 *   <li>{@code outbox.stuck.age.seconds} — age in seconds of the oldest NEW event;
 *       zero when the queue is empty.</li>
 *   <li>{@code outbox.stuck.count} — number of NEW events older than
 *       {@link #STUCK_THRESHOLD_MINUTES} minutes.</li>
 * </ul>
 *
 * <p>Alert rule: fire when {@code outbox.stuck.age.seconds > 300} (5 min)
 * or {@code outbox.stuck.count > 0}.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxStuckEventDetector {

    /** Events in NEW state older than this many minutes are counted as "stuck". */
    static final int STUCK_THRESHOLD_MINUTES = 15;

    private final OutboxEventRepository outboxEventRepository;
    private final MeterRegistry         meterRegistry;

    private final AtomicLong oldestAgeSeconds = new AtomicLong(0);
    private final AtomicLong stuckCount       = new AtomicLong(0);

    @PostConstruct
    void registerGauges() {
        Gauge.builder("outbox.stuck.age.seconds", oldestAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest NEW outbox event (0 when queue is empty)")
                .register(meterRegistry);

        Gauge.builder("outbox.stuck.count", stuckCount, AtomicLong::get)
                .description("Number of NEW outbox events older than " + STUCK_THRESHOLD_MINUTES + " minutes")
                .register(meterRegistry);
    }

    /**
     * Runs every 2 minutes after a 60 s initial delay.
     * Lightweight: reads two aggregate values from the outbox table.
     */
    @Scheduled(fixedRate = 120_000, initialDelay = 60_000)
    public void detectStuckEvents() {
        try (var ctx = WorkloadContext.with(WorkloadType.SCHEDULER)) {
            doDetect();
        }
    }

    private void doDetect() {
        LocalDateTime now = LocalDateTime.now();

        // Age of oldest NEW event
        outboxEventRepository.findOldestCreatedAtInStatuses(
                List.of(OutboxEventStatus.NEW))
                .ifPresentOrElse(
                        oldest -> {
                            long ageSeconds = Duration.between(oldest, now).toSeconds();
                            oldestAgeSeconds.set(ageSeconds);
                            if (ageSeconds > STUCK_THRESHOLD_MINUTES * 60L) {
                                log.warn("OutboxStuckEventDetector: oldest NEW event is {} seconds old " +
                                         "(threshold={}min) — possible stuck outbox",
                                        ageSeconds, STUCK_THRESHOLD_MINUTES);
                            }
                        },
                        () -> oldestAgeSeconds.set(0)
                );

        // Count NEW events older than threshold
        LocalDateTime threshold = now.minusMinutes(STUCK_THRESHOLD_MINUTES);
        long count = outboxEventRepository.countStuckEvents(OutboxEventStatus.NEW, threshold);
        stuckCount.set(count);
        if (count > 0) {
            log.warn("OutboxStuckEventDetector: {} NEW outbox event(s) stuck for >{} minutes",
                    count, STUCK_THRESHOLD_MINUTES);
        }
    }
}
