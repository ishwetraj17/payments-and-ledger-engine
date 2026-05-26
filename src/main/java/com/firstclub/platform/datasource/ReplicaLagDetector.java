package com.firstclub.platform.datasource;

import com.firstclub.platform.datasource.topology.TopologyEventRecorder;
import com.firstclub.platform.datasource.topology.TopologyEventType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Monitors PostgreSQL streaming replication lag and disables the replica
 * routing flag when lag exceeds the configured safety threshold.
 *
 * <h3>Mechanism</h3>
 * The routing decision is driven by {@code pg_stat_replication.replay_lag},
 * which measures how far the replica's applied WAL position lags the primary.
 * When this lag exceeds {@code app.datasource.replica.max-lag-seconds}
 * (default 30 s), the detector clears the {@code replicaRegistered} flag on
 * the routing DataSource, causing all read-routed connections to fall back to
 * the primary.
 *
 * <p>{@code write_lag} is also queried every cycle for observability purposes
 * (metric {@code db.replica.write_lag.seconds}) but does NOT influence routing.
 *
 * <p>Topology state-change events (lag exceeded / recovered) are recorded via
 * {@link TopologyEventRecorder} when one is available in the application context.
 *
 * <h3>Failback hysteresis</h3>
 * To prevent oscillation when lag hovers around the threshold, the replica is
 * only re-enabled after {@code app.datasource.replica.recovery-cycles} (default 3)
 * consecutive safe readings.  A single unsafe reading immediately disables the replica.
 *
 * <p>Only active when {@code app.datasource.replica.enabled=true}.
 */
@Component
@ConditionalOnProperty(name = "app.datasource.replica.enabled", havingValue = "true")
@Slf4j
public class ReplicaLagDetector {

    private static final String REPLAY_LAG_SQL =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(replay_lag))::BIGINT, 0) " +
            "FROM pg_stat_replication";

    private static final String WRITE_LAG_SQL =
            "SELECT COALESCE(EXTRACT(EPOCH FROM MAX(write_lag))::BIGINT, 0) " +
            "FROM pg_stat_replication";

    private final JdbcTemplate                        jdbcTemplate;
    private final PoolSegmentedDataSource              routingDataSource;
    private final MeterRegistry                       meterRegistry;
    private final ObjectProvider<TopologyEventRecorder> topologyRecorderProvider;

    @Value("${app.datasource.replica.max-lag-seconds:30}")
    private long maxLagSeconds = 30;

    /** Number of consecutive safe readings required before re-enabling replica routing. */
    @Value("${app.datasource.replica.recovery-cycles:3}")
    private int recoveryCycles = 3;

    private final AtomicLong    replayLagSeconds    = new AtomicLong(0);
    private final AtomicLong    writeLagSeconds     = new AtomicLong(0);
    private final AtomicBoolean replicaSafe         = new AtomicBoolean(true);
    /** Counts consecutive safe readings since the last unsafe event. Reset on each unsafe reading. */
    private final AtomicInteger consecutiveSafeCount = new AtomicInteger(0);

    public ReplicaLagDetector(JdbcTemplate jdbcTemplate,
                              javax.sql.DataSource dataSource,
                              MeterRegistry meterRegistry,
                              ObjectProvider<TopologyEventRecorder> topologyRecorderProvider) {
        this.jdbcTemplate             = jdbcTemplate;
        this.routingDataSource        = dataSource instanceof PoolSegmentedDataSource psd ? psd : null;
        this.meterRegistry            = meterRegistry;
        this.topologyRecorderProvider = topologyRecorderProvider;
    }

    @PostConstruct
    void registerMetrics() {
        // Primary routing-decision metric: replay_lag
        Gauge.builder("db.replica.replay_lag.seconds", replayLagSeconds, AtomicLong::get)
                .description("Replica WAL replay lag in seconds — used for routing decisions (0 when no replica)")
                .register(meterRegistry);

        // Informational metric: write_lag (not used for routing)
        Gauge.builder("db.replica.write_lag.seconds", writeLagSeconds, AtomicLong::get)
                .description("Replica WAL write lag in seconds — informational only, not used for routing")
                .register(meterRegistry);

        // Legacy gauge kept for backward compatibility with existing dashboards/alerts
        Gauge.builder("db.replica.lag.seconds", replayLagSeconds, AtomicLong::get)
                .description("Replica WAL replay lag in seconds (alias for db.replica.replay_lag.seconds)")
                .register(meterRegistry);

        Gauge.builder("db.replica.safe", replicaSafe, b -> b.get() ? 1.0 : 0.0)
                .description("1 = replica replay lag within threshold; 0 = fallen back to primary")
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 10_000, initialDelay = 15_000)
    public void checkLag() {
        try {
            // Primary routing decision: replay_lag
            Long replayLagMs = jdbcTemplate.queryForObject(REPLAY_LAG_SQL, Long.class);
            long replayLag   = replayLagMs != null ? replayLagMs : 0L;
            replayLagSeconds.set(replayLag);

            // Informational only: write_lag
            try {
                Long writeLagMs = jdbcTemplate.queryForObject(WRITE_LAG_SQL, Long.class);
                writeLagSeconds.set(writeLagMs != null ? writeLagMs : 0L);
            } catch (Exception e) {
                log.debug("[REPLICA-LAG] Could not query write_lag: {}", e.getMessage());
            }

            boolean currentlyWithinThreshold = replayLag <= maxLagSeconds;
            boolean wasSafe = replicaSafe.get();

            if (!currentlyWithinThreshold) {
                // Unsafe reading: immediately fall back; reset hysteresis counter
                consecutiveSafeCount.set(0);
                if (wasSafe) {
                    replicaSafe.set(false);
                    if (routingDataSource != null) {
                        routingDataSource.setReplicaRegistered(false);
                    }
                    log.warn("[REPLICA-LAG] Replay lag {}s exceeds threshold {}s — falling back to primary",
                            replayLag, maxLagSeconds);
                    notifyTopology(TopologyEventType.REPLICA_LAG_EXCEEDED, replayLag);
                }
            } else {
                // Safe reading: only restore after recoveryCycles consecutive safe readings
                int consecutive = consecutiveSafeCount.incrementAndGet();
                if (!wasSafe && consecutive >= recoveryCycles) {
                    replicaSafe.set(true);
                    if (routingDataSource != null) {
                        routingDataSource.setReplicaRegistered(true);
                    }
                    log.info("[REPLICA-LAG] Replay lag {}s within threshold after {} safe readings — replica routing restored",
                            replayLag, consecutive);
                    notifyTopology(TopologyEventType.REPLICA_LAG_RECOVERED, replayLag);
                } else if (!wasSafe) {
                    log.debug("[REPLICA-LAG] Safe reading {}/{} — waiting for hysteresis before restoring replica",
                            consecutive, recoveryCycles);
                }
            }
        } catch (Exception e) {
            log.debug("[REPLICA-LAG] Could not query replication lag: {}", e.getMessage());
        }
    }

    private void notifyTopology(TopologyEventType eventType, long lagSeconds) {
        try {
            TopologyEventRecorder recorder = topologyRecorderProvider.getIfAvailable();
            if (recorder != null) {
                recorder.record(eventType, lagSeconds);
            }
        } catch (Exception e) {
            log.debug("[REPLICA-LAG] Could not record topology event {}: {}", eventType, e.getMessage());
        }
    }

    public long currentLagSeconds()  { return replayLagSeconds.get(); }
    public long currentReplayLagSeconds() { return replayLagSeconds.get(); }
    public long currentWriteLagSeconds()  { return writeLagSeconds.get(); }

    /** Returns {@code true} when the replica replay lag is within the configured threshold. */
    public boolean isReplicaSafe()   { return replicaSafe.get(); }
}
