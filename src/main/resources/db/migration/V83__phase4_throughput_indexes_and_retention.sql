-- =============================================================================
-- V83: Phase 4 — Throughput Indexes, Retention Schema, Autovacuum Tuning
-- =============================================================================
-- Goals:
--   1. Add keyset-cursor-compatible indexes for all retention/cleanup scan paths.
--   2. Create an archival_runs registry consumed by TableRetentionScheduler.
--   3. Tune autovacuum on the four highest-write tables to prevent bloat.
--   4. Add a covering index for the webhook delivery claim-phase query.
--   5. Add a partial index on outbox_events for DONE event cleanup keyset.
-- =============================================================================


-- =============================================================================
-- SECTION 1: KEYSET-CURSOR INDEXES FOR RETENTION PATHS
-- =============================================================================

-- 1a. outbox_events — DONE/FAILED events targeted by the retention purge job.
--   The job uses:
--     WHERE status IN ('DONE','FAILED') AND created_at < :cutoff AND id > :afterId
--     ORDER BY id ASC LIMIT :batchSize
--   Without an index the planner scans the entire table. This partial+composite
--   index covers exactly the rows the retention job reads, ordered by id for
--   stable keyset pagination.
CREATE INDEX IF NOT EXISTS idx_outbox_done_keyset
    ON outbox_events (id ASC)
    WHERE status IN ('DONE', 'FAILED');

-- 1b. idempotency_keys — expired records targeted by the cleanup keyset job.
--   The cleanup job uses:
--     WHERE expires_at < :cutoff AND key > :afterKey
--     ORDER BY key ASC LIMIT :batchSize
--   The existing idx_idempotency_expires_at covers expires_at; we add key
--   to the index so the keyset WHERE id > :after can use an index range.
CREATE INDEX IF NOT EXISTS idx_idempotency_keyset
    ON idempotency_keys (expires_at ASC, key ASC);


-- =============================================================================
-- SECTION 2: COVERING INDEXES FOR HOT API READ PATHS
-- =============================================================================

-- 2a. payment_attempts — covering index for gateway timeout recovery query.
--   PaymentAttemptRepository.findIdsByStatusAndStartedAtBefore uses:
--     WHERE status = 'UNKNOWN' AND started_at < :threshold ORDER BY started_at ASC
--   The existing (payment_intent_id, status) index doesn't help here. This
--   partial covering index makes the recovery scan efficient.
CREATE INDEX IF NOT EXISTS idx_payment_attempts_unknown_recovery
    ON payment_attempts (started_at ASC, id ASC)
    WHERE status = 'UNKNOWN';

-- 2b. merchant_webhook_deliveries — covering index that adds processing_started_at
--   to the existing due-delivery scan. The Phase 3B claim query now includes
--     AND processing_started_at IS NULL
--   and the stale-reset query reads:
--     WHERE status = 'PROCESSING' AND processing_started_at < :staleAfter
--   This index covers both without a separate heap scan.
CREATE INDEX IF NOT EXISTS idx_webhook_delivery_claim
    ON merchant_webhook_deliveries (status, processing_started_at ASC)
    WHERE status IN ('PENDING', 'FAILED', 'PROCESSING');

-- 2c. risk_events — keyset cursor used by RiskScoreDecayService.refreshAllInChunks.
--   The existing query filters WHERE base_score IS NOT NULL AND id > :afterId.
--   The partial index on (id) WHERE base_score IS NOT NULL already exists from
--   V64; this index is listed here as documentation only — do not re-create.

-- 2d. outbox_events — lease extension covers (status, processing_owner).
--   OutboxLeaseHeartbeat.heartbeat() runs:
--     UPDATE ... WHERE status = 'PROCESSING' AND processing_owner = :owner
--   Adding a partial index prevents a full-table scan when many events are active.
CREATE INDEX IF NOT EXISTS idx_outbox_processing_owner
    ON outbox_events (processing_owner)
    WHERE status = 'PROCESSING';


-- =============================================================================
-- SECTION 3: ARCHIVAL RUNS REGISTRY
-- =============================================================================
-- TableRetentionScheduler writes one row per retention run per table_name.
-- Used for operational visibility, drift detection, and idempotent re-runs.

CREATE TABLE IF NOT EXISTS archival_runs (
    id             BIGSERIAL    PRIMARY KEY,
    table_name     VARCHAR(128) NOT NULL,
    run_state      VARCHAR(16)  NOT NULL DEFAULT 'RUNNING',
    rows_deleted   INT          NOT NULL DEFAULT 0,
    cutoff_date    TIMESTAMP    NOT NULL,
    started_at     TIMESTAMP    NOT NULL DEFAULT NOW(),
    completed_at   TIMESTAMP,
    error_message  TEXT,
    CONSTRAINT chk_archival_run_state
        CHECK (run_state IN ('RUNNING', 'COMPLETED', 'FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_archival_runs_table_started
    ON archival_runs (table_name, started_at DESC);

CREATE INDEX IF NOT EXISTS idx_archival_runs_state
    ON archival_runs (run_state)
    WHERE run_state IN ('RUNNING', 'FAILED');


-- =============================================================================
-- SECTION 4: AUTOVACUUM TUNING FOR HIGH-WRITE TABLES
-- =============================================================================
-- Default autovacuum thresholds (50 + 20% of table size) are far too aggressive
-- for large tables. These overrides trigger vacuum and analyze more frequently
-- on the four highest-churn tables, reducing dead tuple bloat and index bloat.
--
-- outbox_events / domain_events: high INSERT rate, moderate UPDATE (status),
--   moderate DELETE (done-event cleanup). Trigger vacuum every 1k dead tuples.
-- payment_attempts: moderate INSERT, moderate UPDATE (status changes).
-- idempotency_keys: high INSERT + DELETE (nightly cleanup).
--
-- Scale factors reduced to 0 so only the per-table tuple threshold governs,
-- not a percentage of an ever-growing table.

ALTER TABLE outbox_events
    SET (autovacuum_vacuum_scale_factor    = 0,
         autovacuum_analyze_scale_factor   = 0,
         autovacuum_vacuum_threshold       = 1000,
         autovacuum_analyze_threshold      = 500,
         autovacuum_vacuum_cost_delay      = 2);

ALTER TABLE domain_events
    SET (autovacuum_vacuum_scale_factor    = 0,
         autovacuum_analyze_scale_factor   = 0,
         autovacuum_vacuum_threshold       = 1000,
         autovacuum_analyze_threshold      = 500,
         autovacuum_vacuum_cost_delay      = 2);

ALTER TABLE payment_attempts
    SET (autovacuum_vacuum_scale_factor    = 0,
         autovacuum_analyze_scale_factor   = 0,
         autovacuum_vacuum_threshold       = 500,
         autovacuum_analyze_threshold      = 250,
         autovacuum_vacuum_cost_delay      = 2);

ALTER TABLE idempotency_keys
    SET (autovacuum_vacuum_scale_factor    = 0,
         autovacuum_analyze_scale_factor   = 0,
         autovacuum_vacuum_threshold       = 500,
         autovacuum_analyze_threshold      = 250,
         autovacuum_vacuum_cost_delay      = 2);
