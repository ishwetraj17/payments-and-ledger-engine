package com.firstclub.outbox.throughput;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Micrometer instruments for outbox throughput observability.
 *
 * <h3>Gauges (sampled per Prometheus scrape)</h3>
 * <ul>
 *   <li>{@code outbox.backlog.age.seconds} — age of the oldest NEW event in the
 *       queue; a growing value indicates the outbox poller is falling behind.</li>
 *   <li>{@code outbox.processing.count} — events currently in PROCESSING state;
 *       a spike with no corresponding drain indicates stuck workers.</li>
 * </ul>
 *
 * <h3>Counters (reset on restart)</h3>
 * <ul>
 *   <li>{@code outbox.polls.total} — total poll invocations.</li>
 *   <li>{@code outbox.items.dispatched.total} — total events dispatched across
 *       all polls (success + failure).</li>
 * </ul>
 *
 * <h3>Timer</h3>
 * <ul>
 *   <li>{@code outbox.poll.duration} — wall-clock duration of a complete poll
 *       cycle (lock + dispatch loop).</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Getter
public class OutboxThroughputMetrics {

    private final OutboxEventRepository outboxEventRepository;
    @Getter private final MeterRegistry meterRegistry;

    /** Alert threshold: backlog older than this triggers an SLA-breach counter increment. */
    static final long SLA_BREACH_SECONDS = 300;

    private Counter pollsTotal;
    private Counter itemsDispatched;
    private Counter slaBreach;
    private Timer   pollDuration;

    private final AtomicLong backlogAgeSeconds    = new AtomicLong(0);
    private final AtomicLong processingCount      = new AtomicLong(0);

    @PostConstruct
    void registerMetrics() {
        pollsTotal = Counter.builder("outbox.polls.total")
                .description("Total outbox poll invocations")
                .register(meterRegistry);

        itemsDispatched = Counter.builder("outbox.items.dispatched.total")
                .description("Total outbox events dispatched (success + failure)")
                .register(meterRegistry);

        slaBreach = Counter.builder("outbox.queue.sla.breach.total")
                .description("Incremented each poll cycle where backlog age exceeds SLA threshold")
                .register(meterRegistry);

        pollDuration = Timer.builder("outbox.poll.duration")
                .description("Wall-clock duration of a complete outbox poll cycle")
                .register(meterRegistry);

        Gauge.builder("outbox.backlog.age.seconds", backlogAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest NEW outbox event (0 = queue empty)")
                .register(meterRegistry);

        Gauge.builder("outbox.processing.count", processingCount, AtomicLong::get)
                .description("Number of outbox events currently in PROCESSING state")
                .register(meterRegistry);
    }

    /**
     * Called periodically (e.g. from the poller) to refresh snapshot gauges.
     * Runs a lightweight read — two count queries and one min-aggregate.
     */
    public void refreshSnapshots() {
        processingCount.set(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING));

        outboxEventRepository.findOldestCreatedAtInStatuses(List.of(OutboxEventStatus.NEW))
                .ifPresentOrElse(oldest -> {
                    long age = Duration.between(oldest, LocalDateTime.now()).toSeconds();
                    backlogAgeSeconds.set(age);
                    if (age >= SLA_BREACH_SECONDS) {
                        slaBreach.increment();
                    }
                }, () -> backlogAgeSeconds.set(0L));
    }
}
