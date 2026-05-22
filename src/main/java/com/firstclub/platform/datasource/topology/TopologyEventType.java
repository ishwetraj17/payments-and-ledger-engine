package com.firstclub.platform.datasource.topology;

/**
 * Enumeration of topology change events recorded in the {@code topology_events} table.
 *
 * <ul>
 *   <li>{@link #PRIMARY_FAILOVER} — the primary database has changed (e.g. after promotion).</li>
 *   <li>{@link #REPLICA_REMOVED} — a replica was removed from the topology.</li>
 *   <li>{@link #REPLICA_ADDED} — a new replica joined the topology.</li>
 *   <li>{@link #REPLICA_LAG_EXCEEDED} — replica replay lag exceeded the routing threshold;
 *       read traffic fell back to the primary.</li>
 *   <li>{@link #REPLICA_LAG_RECOVERED} — replica replay lag dropped back below the threshold;
 *       read traffic restored to the replica.</li>
 * </ul>
 */
public enum TopologyEventType {
    PRIMARY_FAILOVER,
    REPLICA_REMOVED,
    REPLICA_ADDED,
    REPLICA_LAG_EXCEEDED,
    REPLICA_LAG_RECOVERED
}
