-- =============================================================================
-- V85: Phase 2 — Index Coverage for Hot Query Paths
-- =============================================================================
-- Ensures every hot query that appears in @Query annotations or SKIP LOCKED
-- selectors has a covering index. All indexes are IF NOT EXISTS so migration
-- is idempotent on re-apply.
-- =============================================================================

-- ── dunning_attempts ─────────────────────────────────────────────────────────
-- Scheduler queries filter on (dunning_policy_id IS NULL, status, scheduled_at)
-- and (dunning_policy_id IS NOT NULL, status, updated_at).
-- Without indexes these are full-table scans as the table grows.

CREATE INDEX IF NOT EXISTS idx_dunning_attempts_policy_null_status_sched
    ON dunning_attempts (scheduled_at ASC)
    WHERE dunning_policy_id IS NULL;

CREATE INDEX IF NOT EXISTS idx_dunning_attempts_policy_notnull_status_updated
    ON dunning_attempts (updated_at ASC)
    WHERE dunning_policy_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_dunning_attempts_lease_expires
    ON dunning_attempts (lease_expires_at ASC)
    WHERE dunning_policy_id IS NULL
      AND lease_expires_at IS NOT NULL;

-- ── audit_entries ─────────────────────────────────────────────────────────────
-- AuditEntryRepository.findBySuccessFalse orders by occurred_at DESC.
-- Without an index this is a full sequential scan on a high-volume table.

CREATE INDEX IF NOT EXISTS idx_audit_entries_failed_occurred
    ON audit_entries (occurred_at DESC)
    WHERE success = false;

-- ── archival_runs ─────────────────────────────────────────────────────────────
-- ArchiveRunRepository.findStuckRuns filters on run_state='RUNNING'.
-- Already has idx_archival_runs_state from V83, but add covering for completeness.
-- (No-op if idx_archival_runs_state already covers this.)
CREATE INDEX IF NOT EXISTS idx_archival_runs_running_started
    ON archival_runs (started_at ASC)
    WHERE run_state = 'RUNNING';

-- ── outbox_events aggregate sequence ─────────────────────────────────────────
-- OutboxAggregateSequencer queries MAX(aggregate_sequence) WHERE aggregate_type=? AND aggregate_id=?
-- This compound lookup is hot for aggregate-ordered publishing.

CREATE INDEX IF NOT EXISTS idx_outbox_aggregate_sequence
    ON outbox_events (aggregate_type, aggregate_id, aggregate_sequence DESC)
    WHERE aggregate_type IS NOT NULL;

-- ── idempotency_keys merchant lookup ─────────────────────────────────────────
-- IdempotencyService looks up keys by (merchant_id, key) and by expires_at for cleanup.
-- If a compound index doesn't exist yet, add it.

CREATE INDEX IF NOT EXISTS idx_idempotency_merchant_key
    ON idempotency_keys (merchant_id, key);

-- ── partition_management_log ──────────────────────────────────────────────────
-- PartitionManager.getRecordedPartitions filters on parent_table, orders by partition_start.
-- Already covered by primary key and V67, but add an explicit covering index
-- for the ORDER BY partition_start ASC query.

CREATE INDEX IF NOT EXISTS idx_partition_log_parent_start
    ON partition_management_log (parent_table, partition_start ASC);

-- ── fill-factor tuning for high-churn tables ─────────────────────────────────
-- Reduces HOT (Heap Only Tuple) chain fragmentation by leaving room in each
-- data page for in-place updates. outbox_events status transitions are the
-- primary update pattern (NEW → PROCESSING → DONE/FAILED).

ALTER TABLE outbox_events      SET (fillfactor = 80);
ALTER TABLE idempotency_keys   SET (fillfactor = 85);
ALTER TABLE dunning_attempts   SET (fillfactor = 80);
