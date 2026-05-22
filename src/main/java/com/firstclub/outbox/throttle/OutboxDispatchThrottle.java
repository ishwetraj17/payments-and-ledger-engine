package com.firstclub.outbox.throttle;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Adaptive per-event-type dispatch throttle for the outbox poller.
 *
 * <h3>Algorithm</h3>
 * <ul>
 *   <li>Each event type tracks a sliding consecutive-failure counter.</li>
 *   <li>When failures exceed {@code app.outbox.throttle.failure-threshold} (default: 5),
 *       the type is "throttled" for a backoff period.</li>
 *   <li>Backoff duration = {@code base-backoff-ms × 2^min(failures - threshold, max-exponent)}.</li>
 *   <li>A successful dispatch resets the failure counter and lifts the throttle immediately.</li>
 * </ul>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code outbox.throttle.applied.total{eventType}} — throttle decisions applied.</li>
 *   <li>{@code outbox.throttle.active} — number of currently throttled event types.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxDispatchThrottle {

    private final MeterRegistry meterRegistry;

    @Value("${app.outbox.throttle.failure-threshold:5}")
    int failureThreshold = 5;

    @Value("${app.outbox.throttle.base-backoff-ms:1000}")
    long baseBackoffMs = 1_000;

    @Value("${app.outbox.throttle.max-exponent:6}")
    int maxExponent = 6;

    private final ConcurrentMap<String, AtomicInteger> failureCounts  = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AtomicLong>    throttledUntil = new ConcurrentHashMap<>();
    private final AtomicInteger                        activeThrottled = new AtomicInteger(0);

    private Counter throttleAppliedTotal;

    @PostConstruct
    void registerMetrics() {
        throttleAppliedTotal = Counter.builder("outbox.throttle.applied.total")
                .description("Total outbox dispatch throttle decisions applied (skipped due to backoff)")
                .register(meterRegistry);

        Gauge.builder("outbox.throttle.active", activeThrottled, AtomicInteger::get)
                .description("Number of event types currently under dispatch throttle backoff")
                .register(meterRegistry);
    }

    /**
     * Returns {@code true} if dispatch for this event type is currently throttled.
     * Called by the outbox poller before processing each event type.
     */
    public boolean isThrottled(String eventType) {
        AtomicLong until = throttledUntil.get(eventType);
        if (until == null) return false;

        long now = Instant.now().toEpochMilli();
        if (now < until.get()) {
            throttleAppliedTotal.increment();
            return true;
        }
        return false;
    }

    /**
     * Records a successful dispatch for an event type, resetting its failure counter
     * and lifting any active throttle.
     */
    public void recordSuccess(String eventType) {
        AtomicInteger count = failureCounts.get(eventType);
        if (count != null && count.get() >= failureThreshold) {
            activeThrottled.decrementAndGet();
        }
        failureCounts.remove(eventType);
        throttledUntil.remove(eventType);
    }

    /**
     * Records a dispatch failure for an event type. If the failure count crosses the
     * threshold, activates exponential backoff throttle.
     */
    public void recordFailure(String eventType) {
        int failures = failureCounts.computeIfAbsent(eventType, k -> new AtomicInteger(0))
                .incrementAndGet();

        if (failures >= failureThreshold) {
            int exponent = Math.min(failures - failureThreshold, maxExponent);
            long backoffMs = baseBackoffMs * (1L << exponent);
            long until = Instant.now().toEpochMilli() + backoffMs;

            AtomicLong prev = throttledUntil.put(eventType, new AtomicLong(until));
            if (prev == null) {
                activeThrottled.incrementAndGet();
            }

            log.warn("[OUTBOX-THROTTLE] eventType={} failures={} backoff={}ms",
                    eventType, failures, backoffMs);
        }
    }

    int getFailureCount(String eventType) {
        AtomicInteger c = failureCounts.get(eventType);
        return c != null ? c.get() : 0;
    }
}
