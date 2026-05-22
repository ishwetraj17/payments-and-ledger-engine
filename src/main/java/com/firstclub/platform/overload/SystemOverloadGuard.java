package com.firstclub.platform.overload;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Detects JVM heap pressure and signals batch workers to shed non-critical load.
 *
 * <h3>Algorithm</h3>
 * <ul>
 *   <li>Refreshes every 10 seconds via {@link #refresh()}.</li>
 *   <li>If heap utilisation ≥ {@code app.overload.heap-threshold-percent} (default 85 %),
 *       the guard enters overloaded state and callers should skip non-critical batch work.</li>
 *   <li>State clears when utilisation drops below {@code app.overload.heap-clear-percent}
 *       (default 75 %) to prevent rapid oscillation (hysteresis).</li>
 * </ul>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code system.heap.used.percent} — live gauge of heap utilisation.</li>
 *   <li>{@code system.overload.active} — 1 when overloaded, 0 otherwise.</li>
 *   <li>{@code system.overload.activation.total} — counter for each overload entry.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SystemOverloadGuard {

    private final MeterRegistry meterRegistry;

    @Value("${app.overload.heap-threshold-percent:85}")
    int heapThresholdPercent = 85;

    @Value("${app.overload.heap-clear-percent:75}")
    int heapClearPercent = 75;

    private final AtomicBoolean overloaded    = new AtomicBoolean(false);
    private final AtomicInteger heapUsedPercent = new AtomicInteger(0);

    private Counter activationCounter;

    @PostConstruct
    void registerMetrics() {
        activationCounter = Counter.builder("system.overload.activation.total")
                .description("Number of times the system entered heap-pressure overload state")
                .register(meterRegistry);

        Gauge.builder("system.overload.active", overloaded, b -> b.get() ? 1.0 : 0.0)
                .description("1 when heap pressure exceeds threshold; 0 otherwise")
                .register(meterRegistry);

        Gauge.builder("system.heap.used.percent", heapUsedPercent, AtomicInteger::get)
                .description("JVM heap utilisation percent (used/max * 100)")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 10_000, initialDelay = 5_000)
    public void refresh() {
        MemoryMXBean memBean = ManagementFactory.getMemoryMXBean();
        long used = memBean.getHeapMemoryUsage().getUsed();
        long max  = memBean.getHeapMemoryUsage().getMax();

        if (max <= 0) {
            overloaded.set(false);
            return;
        }

        int usedPct = (int) (used * 100L / max);
        heapUsedPercent.set(usedPct);

        boolean currently = overloaded.get();
        if (!currently && usedPct >= heapThresholdPercent) {
            overloaded.set(true);
            activationCounter.increment();
            log.warn("[OVERLOAD] Heap pressure {}% >= threshold {}% — shedding non-critical batch work",
                    usedPct, heapThresholdPercent);
        } else if (currently && usedPct < heapClearPercent) {
            overloaded.set(false);
            log.info("[OVERLOAD] Heap pressure cleared ({}% < {}%)", usedPct, heapClearPercent);
        }
    }

    /** Returns {@code true} if the system is under heap pressure and batch work should be deferred. */
    public boolean isOverloaded() {
        return overloaded.get();
    }

    /** Convenience inverse of {@link #isOverloaded()} for guard-style usage. */
    public boolean shouldRunBatchWork() {
        return !overloaded.get();
    }

    int currentHeapUsedPercent() {
        return heapUsedPercent.get();
    }
}
