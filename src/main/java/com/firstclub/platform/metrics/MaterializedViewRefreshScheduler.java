package com.firstclub.platform.metrics;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Refreshes the three aggregate materialized views created by V84 every 15 minutes.
 *
 * <p>{@code REFRESH MATERIALIZED VIEW CONCURRENTLY} is non-blocking on Postgres 9.4+
 * because it builds the new data in a temp structure and swaps atomically, so live
 * queries against the old data continue throughout the refresh.  Requires at least
 * one {@code UNIQUE INDEX} on each view (created by V84).
 *
 * <p>Only the primary node runs refreshes.  On read replicas the view is
 * automatically up-to-date via streaming replication.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class MaterializedViewRefreshScheduler {

    private static final List<String> VIEWS = List.of(
            "mv_merchant_revenue_summary",
            "mv_subscription_cohort_summary",
            "mv_outbox_status_summary"
    );

    private final JdbcTemplate               jdbcTemplate;
    private final PrimaryOnlySchedulerGuard  primaryOnlyGuard;
    private final MeterRegistry              meterRegistry;

    private Counter refreshTotal;
    private Counter refreshErrors;

    @PostConstruct
    void registerMetrics() {
        refreshTotal  = meterRegistry.counter("mv.refresh.total");
        refreshErrors = meterRegistry.counter("mv.refresh.errors.total");
    }

    @Scheduled(fixedRate = 15 * 60 * 1_000, initialDelay = 5 * 60 * 1_000)
    @WorkloadBound(WorkloadType.RECONCILIATION)
    public void refresh() {
        if (!primaryOnlyGuard.canRunScheduler("mv-refresh")) return;

        for (String view : VIEWS) {
            try {
                // CONCURRENTLY requires the view to have been populated at least once.
                // Try non-blocking CONCURRENT first; fall back to full-table lock if the
                // view is still empty (e.g. on first deployment).
                try {
                    jdbcTemplate.execute("REFRESH MATERIALIZED VIEW CONCURRENTLY " + view);
                } catch (Exception concurrentEx) {
                    if (concurrentEx.getMessage() != null
                            && concurrentEx.getMessage().contains("CONCURRENTLY")) {
                        log.info("[MV-REFRESH] Falling back to full refresh for view={} (first-run or empty)", view);
                        jdbcTemplate.execute("REFRESH MATERIALIZED VIEW " + view);
                    } else {
                        throw concurrentEx;
                    }
                }
                refreshTotal.increment();
                log.debug("[MV-REFRESH] Refreshed view={}", view);
            } catch (Exception e) {
                refreshErrors.increment();
                log.warn("[MV-REFRESH] Failed to refresh view={}: {}", view, e.getMessage());
            }
        }
    }
}
