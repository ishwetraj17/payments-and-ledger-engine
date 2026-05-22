package com.firstclub.platform.metrics;

import com.firstclub.platform.datasource.PoolPressureGuard;
import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Drives periodic refresh of all operational metric snapshots.
 *
 * <p>Runs every 60 seconds on all pods — no cross-instance deduplication
 * required since these are read-only catalog queries and in-process state reads.
 * Using the RECONCILIATION pool keeps catalog scrapes off the API pool.
 */
@Component
@RequiredArgsConstructor
public class DatabaseMetricsRefreshScheduler {

    private final DatabaseOperationalMetrics dbMetrics;
    private final PoolPressureGuard          poolPressureGuard;
    private final JvmPressureMetrics         jvmPressureMetrics;

    @Scheduled(fixedRate = 60_000, initialDelay = 30_000)
    @WorkloadBound(WorkloadType.RECONCILIATION)
    public void refresh() {
        dbMetrics.refreshSnapshots();
        poolPressureGuard.refresh();
        jvmPressureMetrics.refresh();
    }
}
