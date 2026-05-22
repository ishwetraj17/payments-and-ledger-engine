package com.firstclub.platform.datasource;

import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

/**
 * Routes each {@link javax.sql.DataSource#getConnection()} call to the correct
 * HikariCP sub-pool based on three signals, checked in priority order:
 *
 * <ol>
 *   <li><b>Force-primary override</b> — if {@link ForcePrimaryContext#isForcePrimary()} is
 *       {@code true} the connection goes to the workload-based primary pool unconditionally,
 *       overriding any read-replica routing set by a surrounding {@link ReadOnlyRoute}.</li>
 *   <li><b>Read-replica routing</b> — if {@link ReadRouteContext#isReadOnly()} is
 *       {@code true} AND a {@code "REPLICA"} pool was registered in the target
 *       datasource map, the connection goes to the replica pool.  If no replica
 *       pool is configured the routing falls through to workload-based routing
 *       so the caller transparently hits the primary.</li>
 *   <li><b>Workload-pool routing</b> — maps the current {@link WorkloadType}
 *       (API / SCHEDULER / OUTBOX / RECONCILIATION) to its dedicated pool.</li>
 * </ol>
 */
public class PoolSegmentedDataSource extends AbstractRoutingDataSource {

    static final String REPLICA_KEY = "REPLICA";

    private volatile boolean replicaRegistered = false;

    void setReplicaRegistered(boolean registered) {
        this.replicaRegistered = registered;
    }

    @Override
    protected Object determineCurrentLookupKey() {
        if (ForcePrimaryContext.isForcePrimary()) {
            return WorkloadContext.current();
        }
        if (replicaRegistered && ReadRouteContext.isReadOnly()) {
            return REPLICA_KEY;
        }
        return WorkloadContext.current();
    }
}
