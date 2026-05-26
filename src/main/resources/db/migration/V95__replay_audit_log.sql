-- V95: Replay audit log — structured record of all replay operations
--
-- Supplements replay_executions (V91) with a per-event audit trail.
-- replay_executions tracks the bulk operation; replay_audit_log records each
-- individual event replayed/skipped/failed within that operation.
--
-- This enables operators to answer:
--   "Was event 12345 replayed? By whom? When? With what outcome?"
--
-- Volume control: rows are written only when replay_executions.audit_detail=true,
-- or for FAILED/BLOCKED outcomes regardless of that flag, to contain storage costs
-- on large replays.
--
-- NOTE: This migration was applied out-of-order (V95 after V99 was already
-- applied on some deployments). Requires spring.flyway.out-of-order=true.

CREATE TABLE IF NOT EXISTS replay_audit_log (
    id              BIGSERIAL     PRIMARY KEY,
    execution_id    BIGINT        NOT NULL REFERENCES replay_executions(id) ON DELETE CASCADE,
    original_event_id BIGINT      NOT NULL,
    event_type      VARCHAR(128),
    merchant_id     BIGINT,
    outcome         VARCHAR(16)   NOT NULL,   -- REPLAYED, BLOCKED, FAILED, DRY_RUN
    skip_reason     TEXT,
    error_message   TEXT,
    created_at      TIMESTAMP     NOT NULL DEFAULT NOW(),

    CONSTRAINT ck_replay_audit_outcome
        CHECK (outcome IN ('REPLAYED', 'BLOCKED', 'FAILED', 'DRY_RUN'))
);

CREATE INDEX IF NOT EXISTS idx_replay_audit_execution_id
    ON replay_audit_log (execution_id);

CREATE INDEX IF NOT EXISTS idx_replay_audit_original_event_id
    ON replay_audit_log (original_event_id);

CREATE INDEX IF NOT EXISTS idx_replay_audit_merchant_created
    ON replay_audit_log (merchant_id, created_at DESC)
    WHERE merchant_id IS NOT NULL;
