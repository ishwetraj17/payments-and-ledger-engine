package com.shwetraj.platform.datasource;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

/**
 * Registers Micrometer HikariCP metrics for all four connection-pool segments.
 *
 * <p>Each pool emits the following gauges under {@code hikaricp.*}:
 * <ul>
 *   <li>{@code hikaricp.connections.active}   — connections currently in use</li>
 *   <li>{@code hikaricp.connections.idle}     — connections waiting for a caller</li>
 *   <li>{@code hikaricp.connections.pending}  — threads waiting for a connection</li>
 *   <li>{@code hikaricp.connections.total}    — total connections in the pool</li>
 *   <li>{@code hikaricp.connections.timeout.total} — cumulative acquisition timeouts</li>
 * </ul>
 *
 * <p>The {@code pool} tag on every metric carries the pool name
 * ({@code payments-ledger-api-pool}, {@code payments-ledger-scheduler-pool}, etc.), enabling per-pool
 * dashboards and alerts.
 *
 * <h3>Alert thresholds (recommended Grafana rules)</h3>
 * <pre>
 *   hikaricp.connections.pending{pool="payments-ledger-api-pool"} > 0  for 30s  → P0
 *   hikaricp.connections.active / maxPoolSize > 0.9          → P1
 *   hikaricp.connections.timeout.total rate > 0              → P1
 * </pre>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PoolMetricsRegistrar {

    private final MeterRegistry meterRegistry;

    @Qualifier("apiDataSource")
    private final HikariDataSource apiDataSource;

    @Qualifier("schedulerDataSource")
    private final HikariDataSource schedulerDataSource;

    @Qualifier("outboxDataSource")
    private final HikariDataSource outboxDataSource;

    @Qualifier("reconciliationDataSource")
    private final HikariDataSource reconciliationDataSource;

    @PostConstruct
    public void registerMetrics() {
        register(apiDataSource);
        register(schedulerDataSource);
        register(outboxDataSource);
        register(reconciliationDataSource);

        log.info("[POOL-METRICS] Micrometer HikariCP metrics registered for all 4 pool segments");
    }

    private void register(HikariDataSource ds) {
        try {
            ds.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(meterRegistry));
        } catch (Exception e) {
            log.warn("[POOL-METRICS] Failed to register metrics for pool {}: {}",
                    ds.getPoolName(), e.getMessage());
        }
    }
}
