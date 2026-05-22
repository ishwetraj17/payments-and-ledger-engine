package com.firstclub.outbox.throttle;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Measures outbox queue backlog age and derives an adaptive batch multiplier.
 *
 * <p>When pending events age beyond a threshold, the outbox poller should increase
 * its effective batch size to drain the backlog faster. This prevents indefinite
 * queue growth under sustained load spikes.
 *
 * <h3>Pressure levels and multipliers</h3>
 * <ul>
 *   <li>NORMAL (age ≤ {@code app.outbox.backlog.warn-age-minutes}): multiplier = 1</li>
 *   <li>ELEVATED (age > warn, ≤ critical): multiplier = 2</li>
 *   <li>CRITICAL (age > critical): multiplier = 4</li>
 * </ul>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code outbox.backlog.age.seconds} — age of oldest pending event in seconds.</li>
 *   <li>{@code outbox.backlog.pressure.level} — 0/1/2 = NORMAL/ELEVATED/CRITICAL.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxBacklogGuard {

    public static final int MULTIPLIER_NORMAL   = 1;
    public static final int MULTIPLIER_ELEVATED = 2;
    public static final int MULTIPLIER_CRITICAL = 4;

    private static final List<OutboxEventStatus> PENDING_STATUSES =
            List.of(OutboxEventStatus.NEW, OutboxEventStatus.PROCESSING);

    private final OutboxEventRepository outboxEventRepository;
    private final MeterRegistry         meterRegistry;

    @Value("${app.outbox.backlog.warn-age-minutes:5}")
    int warnAgeMinutes = 5;

    @Value("${app.outbox.backlog.critical-age-minutes:15}")
    int criticalAgeMinutes = 15;

    private final AtomicLong    backlogAgeSeconds  = new AtomicLong(0);
    private final AtomicInteger pressureLevel      = new AtomicInteger(0);

    @PostConstruct
    void registerMetrics() {
        Gauge.builder("outbox.backlog.age.seconds", backlogAgeSeconds, AtomicLong::get)
                .description("Age of the oldest pending outbox event in seconds (0 = queue empty)")
                .register(meterRegistry);

        Gauge.builder("outbox.backlog.pressure.level", pressureLevel, AtomicInteger::get)
                .description("0=NORMAL, 1=ELEVATED, 2=CRITICAL based on oldest pending event age")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 30_000, initialDelay = 15_000)
    public void refresh() {
        LocalDateTime oldest = outboxEventRepository
                .findOldestCreatedAtInStatuses(PENDING_STATUSES)
                .orElse(null);

        if (oldest == null) {
            backlogAgeSeconds.set(0);
            pressureLevel.set(0);
            return;
        }

        long ageSeconds = ChronoUnit.SECONDS.between(oldest, LocalDateTime.now());
        backlogAgeSeconds.set(Math.max(0, ageSeconds));

        int level = computePressureLevel(ageSeconds);
        int prev  = pressureLevel.getAndSet(level);

        if (level != prev) {
            log.warn("[OUTBOX-BACKLOG] Pressure level changed {} → {} (oldest event age={}s, warn={}m, critical={}m)",
                    prev, level, ageSeconds, warnAgeMinutes, criticalAgeMinutes);
        }
    }

    private int computePressureLevel(long ageSeconds) {
        long criticalSeconds = (long) criticalAgeMinutes * 60;
        long warnSeconds     = (long) warnAgeMinutes     * 60;
        if (ageSeconds > criticalSeconds) return 2;
        if (ageSeconds > warnSeconds)     return 1;
        return 0;
    }

    /**
     * Returns a batch-size multiplier (1, 2, or 4) callers should apply to their
     * nominal batch size to drain the outbox backlog faster.
     */
    public int adaptiveBatchMultiplier() {
        return switch (pressureLevel.get()) {
            case 2  -> MULTIPLIER_CRITICAL;
            case 1  -> MULTIPLIER_ELEVATED;
            default -> MULTIPLIER_NORMAL;
        };
    }

    /** Current backlog age in seconds (0 when queue is empty). */
    public long currentBacklogAgeSeconds() {
        return backlogAgeSeconds.get();
    }

    /** Current pressure level: 0=NORMAL, 1=ELEVATED, 2=CRITICAL. */
    public int currentPressureLevel() {
        return pressureLevel.get();
    }

    /**
     * Returns the raw integer pressure level for external consumers such as
     * {@link com.firstclub.platform.backpressure.OutboxDepthBackpressureFilter}.
     * Equivalent to {@link #currentPressureLevel()} but named for clarity at
     * call sites that gate HTTP request shedding.
     *
     * @return 0=NORMAL, 1=ELEVATED, 2=CRITICAL
     */
    public int getCurrentPressureLevel() {
        return pressureLevel.get();
    }
}
