package com.firstclub.outbox.shard;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Routes outbox event aggregate types to a fixed shard index.
 *
 * <h3>Sharding strategy</h3>
 * {@code shard = abs(aggregateType.hashCode()) % shardCount}
 *
 * <p>This assigns each aggregate type deterministically to a shard (0..shardCount-1).
 * Each shard can be dispatched by an independent thread, preventing a burst of
 * PAYMENT events from starving SUBSCRIPTION events within the same poll window.
 *
 * <h3>Metrics</h3>
 * {@code outbox.shard.dispatched.total{shard=N}} — events dispatched per shard.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxShardRouter {

    private final MeterRegistry meterRegistry;

    @Value("${app.outbox.shard.count:4}")
    int shardCount = 4;

    private final ConcurrentMap<Integer, Counter> shardCounters = new ConcurrentHashMap<>();

    @PostConstruct
    void registerMetrics() {
        for (int i = 0; i < shardCount; i++) {
            shardCounters.put(i, shardCounter(i));
        }
        log.info("[OUTBOX-SHARD] Router initialized with {} shard(s)", shardCount);
    }

    /**
     * Returns the shard index [0, shardCount) for the given aggregate type.
     * Null or blank aggregate types are mapped to shard 0 (catch-all).
     */
    public int shardFor(String aggregateType) {
        if (aggregateType == null || aggregateType.isBlank()) return 0;
        return Math.abs(aggregateType.hashCode()) % shardCount;
    }

    /**
     * Records an event dispatch for the given aggregate type's shard.
     */
    public void recordDispatched(String aggregateType) {
        int shard = shardFor(aggregateType);
        shardCounters.computeIfAbsent(shard, this::shardCounter).increment();
    }

    public int getShardCount() {
        return shardCount;
    }

    private Counter shardCounter(int shard) {
        return Counter.builder("outbox.shard.dispatched.total")
                .tag("shard", String.valueOf(shard))
                .description("Outbox events dispatched by this shard worker")
                .register(meterRegistry);
    }
}
