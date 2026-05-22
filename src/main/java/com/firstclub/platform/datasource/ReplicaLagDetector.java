package com.firstclub.platform.datasource;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Monitors PostgreSQL streaming replication lag and disables the replica
 * routing flag when lag exceeds the configured safety threshold.
 *
 * <h3>Mechanism</h3>
 * On the primary, {@code pg_stat_replication.write_lag} measures how far the
 * replica WAL write is behind the primary WAL position.  When this lag exceeds
 * {@code app.datasource.replica.max-lag-seconds} (default 30 s), this detector
 * sets {@link ReadRouteContext}-routed connections to fall back to primary by
 * clearing the {@code replicaRegistered} flag on the routing DataSource.
 *
 * <p>Only active when {@code app.datasource.replica.enabled=true}.
 */
@Component
@ConditionalOnProperty(name = "app.datasource.replica.enabled", havingValue = "true")
@Slf4j
public class ReplicaLagDetector {

    private final JdbcTemplate            jdbcTemplate;
    private final PoolSegmentedDataSource  routingDataSource;
    private final MeterRegistry           meterRegistry;

    @Value("${app.datasource.replica.max-lag-seconds:30}")
    private long maxLagSeconds = 30;

    private final AtomicLong    lagSeconds = new AtomicLong(0);
    private final AtomicBoolean replicaSafe = new AtomicBoolean(true);

    public ReplicaLagDetector(JdbcTemplate jdbcTemplate,
                              javax.sql.DataSource dataSource,
                              MeterRegistry meterRegistry) {
        this.jdbcTemplate     = jdbcTemplate;
        this.routingDataSource = dataSource instanceof PoolSegmentedDataSource psd ? psd : null;
        this.meterRegistry    = meterRegistry;
    }

    @PostConstruct
    void registerMetrics() {
        Gauge.builder("db.replica.lag.seconds", lagSeconds, AtomicLong::get)
                .description("Replica WAL write lag in seconds (0 when no replica)")
                .register(meterRegistry);
        Gauge.builder("db.replica.safe", replicaSafe, b -> b.get() ? 1.0 : 0.0)
                .description("1 = replica lag within threshold; 0 = fallen back to primary")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 10_000, initialDelay = 15_000)
    public void checkLag() {
        try {
            Long lagMs = jdbcTemplate.queryForObject(
                    "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(write_lag))::BIGINT, 0) " +
                    "FROM pg_stat_replication",
                    Long.class);
            long lag = lagMs != null ? lagMs : 0L;
            lagSeconds.set(lag);

            boolean safe = lag <= maxLagSeconds;
            boolean wasSafe = replicaSafe.getAndSet(safe);

            if (routingDataSource != null) {
                routingDataSource.setReplicaRegistered(safe);
            }

            if (!safe && wasSafe) {
                log.warn("[REPLICA-LAG] Lag {}s exceeds threshold {}s — falling back to primary",
                        lag, maxLagSeconds);
            } else if (safe && !wasSafe) {
                log.info("[REPLICA-LAG] Lag {}s within threshold — replica routing restored", lag);
            }
        } catch (Exception e) {
            log.debug("[REPLICA-LAG] Could not query replication lag: {}", e.getMessage());
        }
    }

    public long currentLagSeconds() { return lagSeconds.get(); }
    public boolean isReplicaSafe()  { return replicaSafe.get(); }
}
