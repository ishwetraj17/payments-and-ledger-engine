package com.firstclub.platform.datasource.topology;

import java.util.Optional;

/**
 * Abstraction over the live database topology — primary/replica URLs and
 * health state.  Used by routing components to make topology-aware decisions
 * without hard-coupling to a specific discovery mechanism (static config,
 * AWS RDS failover, PgBouncer, etc.).
 */
public interface DatabaseTopologyProvider {

    /** Returns the current primary JDBC URL or hostname. */
    String primaryUrl();

    /** Returns the current replica JDBC URL, or empty if none is configured. */
    Optional<String> replicaUrl();

    /**
     * Whether the replica is currently healthy and accepting routed read connections.
     * Implementations should delegate to lag detection / connectivity checks.
     */
    boolean isReplicaHealthy();

    /**
     * Refresh topology state from the external source (e.g. re-resolve DNS,
     * re-read config, poll a discovery endpoint).  A no-op for static topologies.
     */
    void refresh();
}
