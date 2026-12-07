package com.shwetraj.platform.datasource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Conditionally adds a read-replica HikariCP pool to the routing DataSource.
 *
 * <p>Active only when {@code app.datasource.replica.enabled=true}.  When inactive,
 * all traffic (including {@link ReadOnlyRoute}-annotated methods) hits the primary.
 *
 * <h3>Configuration example</h3>
 * <pre>
 *   app.datasource.replica.enabled=true
 *   app.datasource.replica.url=jdbc:postgresql://replica-host:5432/payments-ledger
 *   app.datasource.replica.max-pool-size=10
 *   app.datasource.replica.pool-name=payments-ledger-replica-pool
 * </pre>
 */
@Configuration
@ConditionalOnProperty(name = "app.datasource.replica.enabled", havingValue = "true")
@Slf4j
public class ReplicaDataSourceConfig {

    @Value("${app.datasource.replica.url}")
    private String replicaUrl;

    @Value("${spring.datasource.username}")
    private String username;

    @Value("${spring.datasource.password}")
    private String password;

    @Value("${spring.datasource.driver-class-name:org.postgresql.Driver}")
    private String driverClassName;

    @Value("${app.datasource.replica.max-pool-size:10}")
    private int maxPoolSize;

    @Value("${app.datasource.replica.min-idle:2}")
    private int minIdle;

    @Value("${app.datasource.replica.connection-timeout:5000}")
    private long connectionTimeout;

    @Value("${app.datasource.replica.pool-name:payments-ledger-replica-pool}")
    private String poolName;

    @Bean("replicaDataSource")
    public HikariDataSource replicaDataSource() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(replicaUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driverClassName);
        config.setPoolName(poolName);
        config.setMaximumPoolSize(maxPoolSize);
        config.setMinimumIdle(minIdle);
        config.setConnectionTimeout(connectionTimeout);
        config.setIdleTimeout(60_000);
        config.setMaxLifetime(1_800_000);
        config.setReadOnly(true);
        config.setConnectionTestQuery("SELECT 1");
        log.info("[REPLICA-POOL] Replica pool configured: url={} maxSize={}", replicaUrl, maxPoolSize);
        return new HikariDataSource(config);
    }

}
