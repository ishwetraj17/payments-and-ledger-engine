package com.firstclub.platform.idempotency;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyMetricsTest {

    SimpleMeterRegistry registry;
    IdempotencyMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new IdempotencyMetrics(registry);
        metrics.registerMetrics();
    }

    @Test
    void allCountersRegistered() {
        assertThat(registry.find("idempotency.request.total").tag("outcome", "HIT").counter()).isNotNull();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "DB_HIT").counter()).isNotNull();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "MISS").counter()).isNotNull();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "IN_FLIGHT").counter()).isNotNull();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "CONFLICT").counter()).isNotNull();
        assertThat(registry.find("idempotency.stuck.reset.total").counter()).isNotNull();
    }

    @Test
    void replayDurationTimerRegistered() {
        assertThat(metrics.getReplayDuration()).isNotNull();
    }

    @Test
    void incrementRedisHit_reflectsInCounter() {
        metrics.getRedisHitTotal().increment();
        metrics.getRedisHitTotal().increment();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "HIT").counter().count())
                .isEqualTo(2.0);
    }

    @Test
    void incrementMiss_reflectsInCounter() {
        metrics.getMissTotal().increment();
        assertThat(registry.find("idempotency.request.total").tag("outcome", "MISS").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void incrementStuckReset_reflectsInCounter() {
        metrics.getStuckResetTotal().increment(3);
        assertThat(registry.find("idempotency.stuck.reset.total").counter().count()).isEqualTo(3.0);
    }
}
