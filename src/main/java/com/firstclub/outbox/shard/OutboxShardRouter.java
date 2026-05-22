package com.firstclub.outbox.shard;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Routes outbox event aggregate types to a consistent-hash shard index.
 *
 * <h3>Sharding strategy</h3>
 * Delegates to {@link ConsistentHashRing} (Ketama-style, 150 virtual nodes per physical shard).
 * Consistent hashing minimises key remapping when the shard count changes — only
 * {@code 1/N} of keys move on average when adding a new shard, compared to a full
 * reshuffle with modulo hashing.
 *
 * <p>Each shard can be dispatched by an independent thread, preventing a burst of
 * PAYMENT events from starving SUBSCRIPTION events within the same poll window.
 *
 * <h3>Metrics</h3>
 * {@code outbox.shard.dispatched.total{shard=N}} — events dispatched per shard.<br>
 * {@code outbox.shard.ring.size} — total virtual-node entries in the consistent hash ring.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OutboxShardRouter {

    private static final int VIRTUAL_NODES_PER_SHARD = 150;

    private final MeterRegistry meterRegistry;

    @Value("${app.outbox.shard.count:4}")
    int shardCount = 4;

    private final ConcurrentMap<Integer, Counter> shardCounters = new ConcurrentHashMap<>();
    private ConsistentHashRing hashRing;

    @PostConstruct
    void registerMetrics() {
        hashRing = new ConsistentHashRing(shardCount, VIRTUAL_NODES_PER_SHARD);
        for (int i = 0; i < shardCount; i++) {
            shardCounters.put(i, shardCounter(i));
        }
        Gauge.builder("outbox.shard.ring.size", hashRing, ConsistentHashRing::size)
                .description("Total virtual-node entries in the consistent hash ring")
                .register(meterRegistry);
        log.info("[OUTBOX-SHARD] Router initialized with {} shard(s), ring size={}",
                shardCount, hashRing.size());
    }

    /**
     * Returns the shard index [0, shardCount) for the given aggregate type using consistent hashing.
     * Null or blank aggregate types are mapped to shard 0 (catch-all).
     */
    public int shardFor(String aggregateType) {
        if (aggregateType == null || aggregateType.isBlank()) return 0;
        return hashRing.shardFor(aggregateType);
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
