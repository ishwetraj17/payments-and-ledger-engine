-- =============================================================================
-- V98: DR Topology Registry
-- =============================================================================
-- Records topology change events (primary failovers, replica additions/removals,
-- lag threshold crossings) for operator review and DR audit trail.
--
-- Populated by TopologyEventRecorder when ReplicaLagDetector detects state
-- transitions. Acknowledged by operators via the /admin/topology/events API.
-- =============================================================================

CREATE TABLE topology_events (
    id              BIGSERIAL    PRIMARY KEY,
    event_type      VARCHAR(32)  NOT NULL,  -- PRIMARY_FAILOVER, REPLICA_REMOVED, REPLICA_ADDED,
                                            -- REPLICA_LAG_EXCEEDED, REPLICA_LAG_RECOVERED
    primary_url     VARCHAR(255),
    replica_url     VARCHAR(255),
    detected_at     TIMESTAMP    NOT NULL DEFAULT NOW(),
    acknowledged    BOOLEAN      NOT NULL DEFAULT false,
    notes           TEXT
);

-- Most queries scan by recency — descending index on detection time
CREATE INDEX IF NOT EXISTS idx_te_detected_at
    ON topology_events (detected_at DESC);

-- Partial index for unacknowledged events — used by the ops controller to
-- surface events pending review without scanning acknowledged historical rows
CREATE INDEX IF NOT EXISTS idx_te_acknowledged
    ON topology_events (acknowledged)
    WHERE NOT acknowledged;
