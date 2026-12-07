package com.shwetraj.platform.datasource.topology;

import com.shwetraj.platform.datasource.ReplicaLagDetector;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Static topology provider that reads primary and replica JDBC URLs from
 * Spring {@code @Value} properties and delegates health-checking to
 * {@link ReplicaLagDetector}.
 *
 * <p>This implementation is suitable for single-primary / single-replica
 * deployments where the topology is fixed at startup. For dynamic topologies
 * (e.g. AWS RDS Multi-AZ automatic failover), replace this bean with a
 * discovery-backed implementation of {@link DatabaseTopologyProvider}.
 *
 * <h3>Properties</h3>
 * <ul>
 *   <li>{@code app.datasource.primary.url} — primary JDBC URL (required)</li>
 *   <li>{@code app.datasource.replica.url} — replica JDBC URL (optional)</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StaticDatabaseTopologyProvider implements DatabaseTopologyProvider {

    @Value("${app.datasource.primary.url:jdbc:postgresql://localhost:5432/payments-ledger}")
    private String primaryJdbcUrl;

    @Value("${app.datasource.replica.url:}")
    private String replicaJdbcUrl;

    /** Optional — not present when replica routing is disabled. */
    private final ObjectProvider<ReplicaLagDetector> lagDetectorProvider;

    @Override
    public String primaryUrl() {
        return primaryJdbcUrl;
    }

    @Override
    public Optional<String> replicaUrl() {
        if (replicaJdbcUrl == null || replicaJdbcUrl.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(replicaJdbcUrl);
    }

    @Override
    public boolean isReplicaHealthy() {
        if (replicaJdbcUrl == null || replicaJdbcUrl.isBlank()) {
            return false;
        }
        ReplicaLagDetector detector = lagDetectorProvider.getIfAvailable();
        if (detector == null) {
            // No lag detector bean — replica routing disabled; treat as unhealthy
            return false;
        }
        return detector.isReplicaSafe();
    }

    /**
     * No-op for static topology — URLs are fixed at startup.
     * Override this method in dynamic implementations to re-resolve endpoints.
     */
    @Override
    public void refresh() {
        log.debug("[TOPOLOGY] StaticDatabaseTopologyProvider.refresh() — no-op (static config)");
    }
}
