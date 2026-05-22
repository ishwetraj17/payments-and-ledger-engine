package com.firstclub.platform.idempotency;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Micrometer instruments for idempotency filter observability.
 *
 * <h3>Counters</h3>
 * <ul>
 *   <li>{@code idempotency.request.total{outcome=HIT}} — Redis cache hit (response replayed).</li>
 *   <li>{@code idempotency.request.total{outcome=DB_HIT}} — DB hit (Redis miss, DB found).</li>
 *   <li>{@code idempotency.request.total{outcome=MISS}} — first-time request (no prior record).</li>
 *   <li>{@code idempotency.request.total{outcome=IN_FLIGHT}} — 409 returned (key in-flight).</li>
 *   <li>{@code idempotency.request.total{outcome=CONFLICT}} — 422 returned (mismatch).</li>
 *   <li>{@code idempotency.stuck.reset.total}} — stuck PROCESSING records reset to FAILED_RETRYABLE.</li>
 * </ul>
 *
 * <h3>Timer</h3>
 * <ul>
 *   <li>{@code idempotency.replay.duration} — wall-clock time to replay a cached response.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Getter
public class IdempotencyMetrics {

    private final MeterRegistry meterRegistry;

    private Counter redisHitTotal;
    private Counter dbHitTotal;
    private Counter missTotal;
    private Counter inFlightTotal;
    private Counter conflictTotal;
    private Counter stuckResetTotal;
    private Timer   replayDuration;

    @PostConstruct
    void registerMetrics() {
        redisHitTotal = counter("HIT",       "Redis fast-path hit; response replayed from cache");
        dbHitTotal    = counter("DB_HIT",    "DB hit after Redis miss; response replayed from DB");
        missTotal     = counter("MISS",      "First-time idempotency key; request processed fresh");
        inFlightTotal = counter("IN_FLIGHT", "Request rejected with 409 — key already in-flight");
        conflictTotal = counter("CONFLICT",  "Request rejected with 422 — endpoint or body mismatch");

        stuckResetTotal = Counter.builder("idempotency.stuck.reset.total")
                .description("PROCESSING records reset to FAILED_RETRYABLE by stuck-cleanup")
                .register(meterRegistry);

        replayDuration = Timer.builder("idempotency.replay.duration")
                .description("Wall-clock time to replay a cached idempotency response")
                .publishPercentiles(0.5, 0.95, 0.99)
                .maximumExpectedValue(Duration.ofMillis(100))
                .register(meterRegistry);
    }

    private Counter counter(String outcome, String description) {
        return Counter.builder("idempotency.request.total")
                .tag("outcome", outcome)
                .description(description)
                .register(meterRegistry);
    }
}
