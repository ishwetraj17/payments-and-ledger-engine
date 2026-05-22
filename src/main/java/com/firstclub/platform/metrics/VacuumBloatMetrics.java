package com.firstclub.platform.metrics;

import com.firstclub.platform.datasource.WorkloadBound;
import com.firstclub.platform.datasource.WorkloadType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks table bloat and autovacuum health for the five highest-write tables.
 *
 * <h3>Metrics exposed</h3>
 * <ul>
 *   <li>{@code db.dead.tup.count{table=X}} — live dead-tuple count per table.
 *       Values consistently above 10k indicate autovacuum is falling behind.</li>
 *   <li>{@code db.last.autovacuum.seconds.ago{table=X}} — seconds since the
 *       last autovacuum run.  Values above 3600 (1h) on high-write tables
 *       indicate that autovacuum is blocked or misconfigured.</li>
 *   <li>{@code db.bloat.ratio.pct{table=X}} — estimated bloat as percent of
 *       table size, derived from {@code n_dead_tup / GREATEST(n_live_tup,1)}.</li>
 * </ul>
 *
 * <p>Snapshots refresh every 5 minutes using the RECONCILIATION pool so they
 * do not compete with API traffic.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class VacuumBloatMetrics {

    private static final List<String> MONITORED_TABLES = List.of(
            "outbox_events",
            "domain_events",
            "idempotency_keys",
            "payment_attempts",
            "audit_entries"
    );

    private final JdbcTemplate  jdbcTemplate;
    private final MeterRegistry meterRegistry;

    private final Map<String, AtomicLong> deadTupCount        = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastVacuumSecondsAgo = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> bloatRatioPct       = new ConcurrentHashMap<>();

    @PostConstruct
    public void registerGauges() {
        for (String table : MONITORED_TABLES) {
            AtomicLong dead    = new AtomicLong(0);
            AtomicLong lag     = new AtomicLong(0);
            AtomicLong bloat   = new AtomicLong(0);

            deadTupCount.put(table, dead);
            lastVacuumSecondsAgo.put(table, lag);
            bloatRatioPct.put(table, bloat);

            Gauge.builder("db.dead.tup.count", dead, AtomicLong::get)
                    .tag("table", table).register(meterRegistry);
            Gauge.builder("db.last.autovacuum.seconds.ago", lag, AtomicLong::get)
                    .tag("table", table).register(meterRegistry);
            Gauge.builder("db.bloat.ratio.pct", bloat, AtomicLong::get)
                    .tag("table", table).register(meterRegistry);
        }
    }

    @Scheduled(fixedRate = 5 * 60_000, initialDelay = 60_000)
    @WorkloadBound(WorkloadType.RECONCILIATION)
    public void refresh() {
        for (String table : MONITORED_TABLES) {
            try {
                refreshTable(table);
            } catch (Exception e) {
                log.warn("[VACUUM-METRICS] Failed to refresh table={}: {}", table, e.getMessage());
            }
        }
    }

    // ── internal ────────────────────────────────────────────────────────────────

    private void refreshTable(String table) {
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT n_dead_tup, n_live_tup, " +
                "       EXTRACT(EPOCH FROM (NOW() - last_autovacuum))::BIGINT AS vacuum_lag " +
                "FROM   pg_stat_user_tables " +
                "WHERE  relname = ?",
                table);

        long dead = toLong(row.get("n_dead_tup"));
        long live = toLong(row.get("n_live_tup"));
        long lag  = toLong(row.get("vacuum_lag"));

        deadTupCount.get(table).set(dead);
        lastVacuumSecondsAgo.get(table).set(lag);
        long bloat = live > 0 ? (dead * 100) / live : 0;
        bloatRatioPct.get(table).set(bloat);

        if (dead > 50_000) {
            log.warn("[VACUUM-METRICS] High dead tuples table={} dead={} live={}", table, dead, live);
        }
    }

    private static long toLong(Object val) {
        if (val == null) return 0L;
        if (val instanceof Number n) return n.longValue();
        return 0L;
    }
}
