package com.firstclub.platform.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Supplements Spring Boot Actuator's JVM metrics with memory-pressure
 * and GC-pressure gauges that are relevant to a high-throughput OLTP service.
 *
 * <h3>Key metrics</h3>
 * <ul>
 *   <li>{@code jvm.heap.used.pct} — heap used as % of max; alert above 85%.</li>
 *   <li>{@code jvm.old.gen.used.pct} — old-gen pressure; high values precede
 *       long GC pauses.</li>
 *   <li>{@code jvm.gc.pause.recent.ms} — most recent GC pause in ms;
 *       spikes indicate stop-the-world events.</li>
 *   <li>{@code jvm.threads.active} — live thread count; runaway growth indicates
 *       a thread-leak or executor misconfiguration.</li>
 * </ul>
 *
 * <p>Spring Boot Actuator already exposes raw JVM metrics via
 * {@code micrometer-jvm-extras}; these gauges provide derived pressure
 * indicators that are easier to alert on.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class JvmPressureMetrics {

    private final MeterRegistry meterRegistry;

    /** Alert threshold: GC pause delta exceeding this ms triggers a breach counter increment. */
    @Value("${app.jvm.gc.pause-threshold-ms:200}")
    long gcPauseThresholdMs = 200;

    private final AtomicLong heapUsedPct     = new AtomicLong(0);
    private final AtomicLong oldGenUsedPct   = new AtomicLong(0);
    private final AtomicLong recentGcPauseMs = new AtomicLong(0);

    // Tracks the last-seen cumulative GC time so we can report delta per refresh cycle.
    private long lastCumulativeGcMs = 0;

    private Counter gcPauseSlaBreachCounter;

    @PostConstruct
    public void registerGauges() {
        Gauge.builder("jvm.heap.used.pct", heapUsedPct, AtomicLong::get)
                .description("Heap used as percent of max")
                .register(meterRegistry);

        Gauge.builder("jvm.old.gen.used.pct", oldGenUsedPct, AtomicLong::get)
                .description("Old-gen / tenured heap used as percent of max")
                .register(meterRegistry);

        Gauge.builder("jvm.gc.pause.recent.ms", recentGcPauseMs, AtomicLong::get)
                .description("GC time delta (ms) accumulated since the last refresh cycle")
                .register(meterRegistry);

        Gauge.builder("jvm.threads.active", this,
                        self -> ManagementFactory.getThreadMXBean().getThreadCount())
                .description("Live JVM thread count")
                .register(meterRegistry);

        gcPauseSlaBreachCounter = Counter.builder("jvm.gc.pause.sla.breach.total")
                .description("Incremented each refresh cycle where GC time delta exceeds the SLA threshold")
                .register(meterRegistry);
    }

    /**
     * Refreshes derived pressure gauges.  Should be called every ~10 s
     * (e.g. from {@link DatabaseMetricsRefreshScheduler} or its own scheduler).
     */
    public void refresh() {
        Runtime rt = Runtime.getRuntime();
        long maxHeap  = rt.maxMemory();
        long usedHeap = rt.totalMemory() - rt.freeMemory();
        if (maxHeap > 0) {
            heapUsedPct.set(usedHeap * 100 / maxHeap);
        }

        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP
                    && (pool.getName().contains("Old") || pool.getName().contains("Tenured"))) {
                long max  = pool.getUsage().getMax();
                long used = pool.getUsage().getUsed();
                if (max > 0) {
                    oldGenUsedPct.set(used * 100 / max);
                }
                break;
            }
        }

        long cumulativeGcMs = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = gc.getCollectionTime();
            if (t >= 0) cumulativeGcMs += t;
        }
        long delta = Math.max(0, cumulativeGcMs - lastCumulativeGcMs);
        lastCumulativeGcMs = cumulativeGcMs;
        recentGcPauseMs.set(delta);

        if (delta >= gcPauseThresholdMs) {
            gcPauseSlaBreachCounter.increment();
            log.warn("[JVM-GC] GC pause delta {}ms exceeded threshold {}ms in this cycle",
                    delta, gcPauseThresholdMs);
        }
    }
}
