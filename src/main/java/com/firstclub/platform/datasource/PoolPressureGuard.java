package com.firstclub.platform.datasource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Monitors the scheduler and outbox HikariCP pools for connection saturation.
 *
 * <p>When active connections in either pool exceed
 * {@code app.pool.pressure.threshold-pct} (default 80%) of the pool's
 * maximum size, this guard enters <em>degraded mode</em> and signals
 * schedulers to yield.
 *
 * <h3>Usage by schedulers</h3>
 * <pre>
 *   if (poolPressureGuard.isDegraded()) {
 *       log.info("Pool pressure high — skipping this cycle");
 *       return;
 *   }
 * </pre>
 *
 * <h3>Metrics</h3>
 * Exposes {@code pool.pressure.degraded} gauge (0 = healthy, 1 = degraded)
 * and {@code pool.pressure.active.pct} per pool.
 */
@Component
@Slf4j
public class PoolPressureGuard {

    private final HikariDataSource schedulerPool;
    private final HikariDataSource outboxPool;
    private final MeterRegistry    meterRegistry;

    @Value("${app.pool.pressure.threshold-pct:80}")
    private int thresholdPct = 80;

    private final AtomicBoolean degraded = new AtomicBoolean(false);
    private final AtomicInteger schedulerPressurePct = new AtomicInteger(0);
    private final AtomicInteger outboxPressurePct    = new AtomicInteger(0);

    public PoolPressureGuard(
            @Qualifier("schedulerDataSource") HikariDataSource schedulerPool,
            @Qualifier("outboxDataSource")    HikariDataSource outboxPool,
            MeterRegistry meterRegistry) {
        this.schedulerPool = schedulerPool;
        this.outboxPool    = outboxPool;
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    public void registerMetrics() {
        meterRegistry.gauge("pool.pressure.degraded", degraded, b -> b.get() ? 1.0 : 0.0);
        Gauge.builder("pool.pressure.active.pct", schedulerPressurePct, AtomicInteger::get)
                .tag("pool", "scheduler")
                .register(meterRegistry);
        Gauge.builder("pool.pressure.active.pct", outboxPressurePct, AtomicInteger::get)
                .tag("pool", "outbox")
                .register(meterRegistry);
    }

    /**
     * Refreshes the pressure snapshot.  Should be called periodically (e.g. every
     * 5 seconds) by a low-overhead background task.  Schedulers call
     * {@link #isDegraded()} against the cached snapshot — not live JDBC metrics.
     */
    public void refresh() {
        int schedulerPct = activePct(schedulerPool);
        int outboxPct    = activePct(outboxPool);

        schedulerPressurePct.set(schedulerPct);
        outboxPressurePct.set(outboxPct);

        boolean nowDegraded = schedulerPct >= thresholdPct || outboxPct >= thresholdPct;
        boolean wasDegraded = degraded.getAndSet(nowDegraded);

        if (nowDegraded && !wasDegraded) {
            log.warn("[POOL-PRESSURE] Degraded mode: scheduler={}% outbox={}% (threshold={}%)",
                    schedulerPct, outboxPct, thresholdPct);
        } else if (!nowDegraded && wasDegraded) {
            log.info("[POOL-PRESSURE] Pressure relieved: scheduler={}% outbox={}%",
                    schedulerPct, outboxPct);
        }
    }

    /** Returns {@code true} when pool pressure is above the configured threshold. */
    public boolean isDegraded() {
        return degraded.get();
    }

    public int schedulerPressurePct() { return schedulerPressurePct.get(); }
    public int outboxPressurePct()    { return outboxPressurePct.get(); }

    // ── internal ────────────────────────────────────────────────────────────────

    private static int activePct(HikariDataSource ds) {
        try {
            HikariPool pool = (HikariPool) ds.getHikariPoolMXBean();
            if (pool == null) return 0;
            int active = pool.getActiveConnections();
            int max    = ds.getMaximumPoolSize();
            return max > 0 ? (active * 100) / max : 0;
        } catch (Exception e) {
            return 0;
        }
    }
}
