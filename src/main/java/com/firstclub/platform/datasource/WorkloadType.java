package com.firstclub.platform.datasource;

/**
 * Identifies which application workload class is executing on the current thread.
 *
 * Used by {@link WorkloadContext} (ThreadLocal) and {@link PoolSegmentedDataSource}
 * (AbstractRoutingDataSource) to route each database connection acquisition to the
 * correct HikariCP sub-pool.
 *
 * Pool assignments:
 * <ul>
 *   <li>{@link #API} — HTTP request threads (Tomcat). Default when no context is set.</li>
 *   <li>{@link #SCHEDULER} — All scheduled jobs (dunning, renewal, webhook dispatch).</li>
 *   <li>{@link #OUTBOX} — Outbox poller, lease heartbeat, lease recovery.</li>
 *   <li>{@link #RECONCILIATION} — Nightly reconciliation and settlement sweeps.</li>
 * </ul>
 */
public enum WorkloadType {

    /** HTTP request-serving threads. Default when no context is explicitly set. */
    API,

    /** Scheduled jobs: dunning, renewal, risk maintenance, snapshot generation. */
    SCHEDULER,

    /** Outbox poller, lease heartbeat, dead-letter recovery. */
    OUTBOX,

    /**
     * Nightly reconciliation and settlement.  These use SERIALIZABLE isolation
     * and long-running SELECT FOR UPDATE — isolated to prevent starving the API pool.
     */
    RECONCILIATION
}
