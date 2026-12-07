package com.shwetraj.platform.datasource;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Pool-specific configuration for each workload segment.
 *
 * <p>Each workload class (api, scheduler, outbox, reconciliation) has an independent
 * HikariCP pool with its own sizing, timeouts, and leak-detection threshold.  These
 * settings ensure that a slow workload (e.g. a long-running scheduler batch) cannot
 * exhaust the connection budget for other workloads.
 *
 * <p>Bind key: {@code app.datasource}.  Sub-groups: {@code api}, {@code scheduler},
 * {@code outbox}, {@code reconciliation}.
 *
 * <h3>Pool sizing rationale (prod)</h3>
 * <ul>
 *   <li>API pool (30 connections): covers Tomcat's request-thread concurrency at
 *       ~300 TPS with 100ms avg query time (30 = 300 * 0.1).</li>
 *   <li>Scheduler pool (15 connections): covers 12 concurrent schedulers plus
 *       {@link com.shwetraj.platform.scheduler.SchedulerExecutionRecorder} overhead.</li>
 *   <li>Outbox pool (15 connections): covers parallel event dispatch workers.</li>
 *   <li>Reconciliation pool (10 connections): isolates long-running SERIALIZABLE
 *       scans from the API and scheduler pools.</li>
 * </ul>
 *
 * <p>Total per pod at prod settings: 70 connections.  Requires PostgreSQL
 * {@code max_connections} ≥ 70 × pods + headroom.  Use PgBouncer in transaction
 * pooling mode before scaling beyond 3 pods.
 */
@Component
@ConfigurationProperties(prefix = "app.datasource")
@Getter
@Setter
public class PoolProperties {

    // statementTimeoutMs: 0 = inherit server default (no per-pool override)
    private PoolConfig api           = new PoolConfig(5,  1, 5_000,  30_000, 60_000, 1_800_000, "payments-ledger-api-pool",           5_000,  2_000);
    private PoolConfig scheduler     = new PoolConfig(3,  1, 30_000, 60_000, 60_000, 1_800_000, "payments-ledger-scheduler-pool",   120_000,  5_000);
    private PoolConfig outbox        = new PoolConfig(3,  1, 15_000, 60_000, 60_000, 1_800_000, "payments-ledger-outbox-pool",       10_000,  3_000);
    private PoolConfig reconciliation = new PoolConfig(2, 1, 30_000, 60_000, 60_000, 1_800_000, "payments-ledger-reconciliation-pool", 300_000, 10_000);

    @Getter
    @Setter
    public static class PoolConfig {

        /** Maximum number of connections in the pool. */
        private int maxPoolSize;

        /** Minimum number of idle connections to maintain. */
        private int minIdle;

        /**
         * Maximum milliseconds to wait for a connection before throwing an exception.
         * API pool should be short (fail fast for HTTP); scheduler pool can be longer.
         */
        private long connectionTimeout;

        /**
         * Milliseconds after which an idle connection is removed.
         * Default: 60 s (keeps pools lean during off-peak hours).
         */
        private long idleTimeout;

        /**
         * Milliseconds after which a connection is retired (prevent stale connections).
         * Default: 60 s — matches PgBouncer pool_connection_lifetime to avoid
         * server-side connection reuse confusion.
         */
        private long keepaliveTime;

        /** Maximum lifetime of a connection in milliseconds. */
        private long maxLifetime;

        /** HikariCP pool name for Micrometer metric tagging. */
        private String poolName;

        /**
         * PostgreSQL statement_timeout in milliseconds applied at connection init time.
         * 0 = inherit server default (no SET issued). Applied as
         * {@code SET statement_timeout = Xms} via connectionInitSql.
         */
        private long statementTimeoutMs;

        /**
         * PostgreSQL lock_timeout in milliseconds applied at connection init time.
         * Prevents indefinite blocking on row-level locks.
         * 0 = inherit server default.
         */
        private long lockTimeoutMs;

        public PoolConfig(int maxPoolSize, int minIdle, long connectionTimeout,
                          long idleTimeout, long keepaliveTime, long maxLifetime, String poolName) {
            this.maxPoolSize = maxPoolSize;
            this.minIdle = minIdle;
            this.connectionTimeout = connectionTimeout;
            this.idleTimeout = idleTimeout;
            this.keepaliveTime = keepaliveTime;
            this.maxLifetime = maxLifetime;
            this.poolName = poolName;
        }

        public PoolConfig(int maxPoolSize, int minIdle, long connectionTimeout,
                          long idleTimeout, long keepaliveTime, long maxLifetime, String poolName,
                          long statementTimeoutMs, long lockTimeoutMs) {
            this(maxPoolSize, minIdle, connectionTimeout, idleTimeout, keepaliveTime, maxLifetime, poolName);
            this.statementTimeoutMs = statementTimeoutMs;
            this.lockTimeoutMs = lockTimeoutMs;
        }
    }
}
