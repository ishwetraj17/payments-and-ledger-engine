package com.shwetraj.platform.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.lang.Nullable;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;

/**
 * Creates four independent HikariCP connection pools and wires them behind a
 * {@link PoolSegmentedDataSource} (AbstractRoutingDataSource).
 *
 * <h3>Pool assignment</h3>
 * <pre>
 *   WorkloadType.API            → payments-ledger-api-pool           (HTTP request threads)
 *   WorkloadType.SCHEDULER      → payments-ledger-scheduler-pool     (All scheduled jobs)
 *   WorkloadType.OUTBOX         → payments-ledger-outbox-pool        (Outbox poller + heartbeat)
 *   WorkloadType.RECONCILIATION → payments-ledger-reconciliation-pool (Nightly recon + settlement)
 * </pre>
 *
 * <h3>Spring Boot auto-configuration</h3>
 * Declaring a {@code @Primary DataSource} bean causes Spring Boot's
 * {@code DataSourceAutoConfiguration} to back off.  The JPA {@code EntityManagerFactory}
 * and {@code JpaTransactionManager} auto-configured by {@code HibernateJpaAutoConfiguration}
 * will receive the routing DataSource — all JPA repositories transparently use it.
 *
 * <h3>Connection timeout strategy</h3>
 * <ul>
 *   <li>API pool: short timeout (fail-fast for HTTP requests).</li>
 *   <li>Scheduler pool: longer timeout (batch jobs can wait briefly if needed).</li>
 *   <li>Outbox pool: medium timeout (poller should not block indefinitely).</li>
 *   <li>Reconciliation pool: longer timeout (nightly; can afford to wait).</li>
 * </ul>
 */
@Configuration
@Slf4j
public class SegmentedDataSourceConfig {

    @Value("${spring.datasource.url}")
    private String jdbcUrl;

    @Value("${spring.datasource.username}")
    private String username;

    @Value("${spring.datasource.password}")
    private String password;

    @Value("${spring.datasource.driver-class-name:org.postgresql.Driver}")
    private String driverClassName;

    // ── Sub-pool factory ────────────────────────────────────────────────────────

    @Bean("apiDataSource")
    public HikariDataSource apiDataSource(PoolProperties props) {
        return buildPool(props.getApi());
    }

    @Bean("schedulerDataSource")
    public HikariDataSource schedulerDataSource(PoolProperties props) {
        return buildPool(props.getScheduler());
    }

    @Bean("outboxDataSource")
    public HikariDataSource outboxDataSource(PoolProperties props) {
        return buildPool(props.getOutbox());
    }

    @Bean("reconciliationDataSource")
    public HikariDataSource reconciliationDataSource(PoolProperties props) {
        return buildPool(props.getReconciliation());
    }

    // ── Routing DataSource (primary) ────────────────────────────────────────────

    /**
     * The routing DataSource is the {@code @Primary} bean consumed by Spring Boot's
     * JPA auto-configuration (EntityManagerFactory, JpaTransactionManager, JdbcTemplate).
     *
     * <p>Calling {@link javax.sql.DataSource#getConnection()} on this bean delegates to
     * {@link PoolSegmentedDataSource#determineCurrentLookupKey()}, which reads the
     * thread's {@link WorkloadContext} and returns the matching sub-pool connection.
     */
    @Bean
    @Primary
    public DataSource dataSource(
            @Qualifier("apiDataSource")             HikariDataSource apiDataSource,
            @Qualifier("schedulerDataSource")       HikariDataSource schedulerDataSource,
            @Qualifier("outboxDataSource")          HikariDataSource outboxDataSource,
            @Qualifier("reconciliationDataSource")  HikariDataSource reconciliationDataSource,
            @Nullable @Qualifier("replicaDataSource") HikariDataSource replicaDataSource) {

        Map<Object, Object> targets = new HashMap<>();
        targets.put(WorkloadType.API,             apiDataSource);
        targets.put(WorkloadType.SCHEDULER,       schedulerDataSource);
        targets.put(WorkloadType.OUTBOX,          outboxDataSource);
        targets.put(WorkloadType.RECONCILIATION,  reconciliationDataSource);

        PoolSegmentedDataSource routing = new PoolSegmentedDataSource();

        if (replicaDataSource != null) {
            targets.put(PoolSegmentedDataSource.REPLICA_KEY, replicaDataSource);
            routing.setReplicaRegistered(true);
            log.info("[POOL-SEGMENTATION] Replica pool registered: maxSize={}",
                    replicaDataSource.getMaximumPoolSize());
        }

        routing.setTargetDataSources(targets);
        routing.setDefaultTargetDataSource(apiDataSource);
        routing.afterPropertiesSet();

        log.info("[POOL-SEGMENTATION] Routing DataSource initialized: api={} scheduler={} outbox={} recon={}",
                apiDataSource.getMaximumPoolSize(),
                schedulerDataSource.getMaximumPoolSize(),
                outboxDataSource.getMaximumPoolSize(),
                reconciliationDataSource.getMaximumPoolSize());

        return routing;
    }

    // ── Internal ────────────────────────────────────────────────────────────────

    private HikariDataSource buildPool(PoolProperties.PoolConfig cfg) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driverClassName);
        config.setPoolName(cfg.getPoolName());
        config.setMaximumPoolSize(cfg.getMaxPoolSize());
        config.setMinimumIdle(cfg.getMinIdle());
        config.setConnectionTimeout(cfg.getConnectionTimeout());
        config.setIdleTimeout(cfg.getIdleTimeout());
        config.setMaxLifetime(cfg.getMaxLifetime());

        // Keepalive ping prevents idle connections from being terminated by the
        // network / load balancer / PgBouncer before max-lifetime expires.
        if (cfg.getKeepaliveTime() > 0) {
            config.setKeepaliveTime(cfg.getKeepaliveTime());
        }

        // Leak detection: warn when a connection is held longer than 60 s.
        // Helps catch unreleased connections from long-running scheduler transactions.
        config.setLeakDetectionThreshold(60_000);

        // Per-pool statement and lock timeouts enforced at the PostgreSQL session level.
        // This caps runaway queries before they consume pool connections and cause cascading
        // starvation. Applied via connectionInitSql so every acquired connection inherits it.
        if ("org.postgresql.Driver".equals(driverClassName)
                && (cfg.getStatementTimeoutMs() > 0 || cfg.getLockTimeoutMs() > 0)) {
            StringBuilder initSql = new StringBuilder();
            if (cfg.getStatementTimeoutMs() > 0) {
                initSql.append("SET statement_timeout = ").append(cfg.getStatementTimeoutMs()).append("; ");
            }
            if (cfg.getLockTimeoutMs() > 0) {
                initSql.append("SET lock_timeout = ").append(cfg.getLockTimeoutMs()).append(";");
            }
            config.setConnectionInitSql(initSql.toString().trim());
        }

        // Connection test query — validates connections at acquisition time.
        config.setConnectionTestQuery("SELECT 1");

        log.debug("[POOL-SEGMENTATION] Building pool name={} maxSize={} connectionTimeout={}ms",
                cfg.getPoolName(), cfg.getMaxPoolSize(), cfg.getConnectionTimeout());

        return new HikariDataSource(config);
    }
}
