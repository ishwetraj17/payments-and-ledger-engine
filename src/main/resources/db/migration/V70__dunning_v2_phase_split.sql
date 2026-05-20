-- ============================================================================
-- V70 — DunningServiceV2 Phase-Split Hardening
--
-- Two changes required for the Phase-0/A/B/C transactional redesign:
--
-- 1. Extend the status CHECK constraint to allow the new transient
--    IN_PROGRESS value. Attempts move SCHEDULED → IN_PROGRESS atomically
--    in the claim transaction (Phase 0), then resolve to SUCCESS or FAILED
--    in Phase C. IN_PROGRESS is never a terminal state.
--
-- 2. Add a nullable pi_id column so Phase A can persist the PaymentIntent ID
--    before the gateway call. If the JVM crashes between Phase A commit and
--    Phase C, the next processing cycle reuses the same PI instead of
--    creating an orphaned duplicate.
-- ============================================================================

-- 1. Drop the existing inline CHECK constraint (auto-named by PostgreSQL)
--    and re-add it with IN_PROGRESS included.
ALTER TABLE dunning_attempts
    DROP CONSTRAINT IF EXISTS dunning_attempts_status_check;

ALTER TABLE dunning_attempts
    ADD CONSTRAINT dunning_attempts_status_check
        CHECK (status IN ('SCHEDULED', 'IN_PROGRESS', 'SUCCESS', 'FAILED'));

-- 2. Add nullable pi_id for idempotent PI reuse across Phase A / Phase C.
--    No FK reference here — payment_intents is the v1 table; v2 intents live
--    in payment_intents_v2. Keeping this as an unkeyed integer avoids a
--    cross-version FK complexity while still providing the crash-recovery ID.
ALTER TABLE dunning_attempts
    ADD COLUMN IF NOT EXISTS pi_id BIGINT NULL;

-- Index for operational queries: find IN_PROGRESS attempts (stale detection)
CREATE INDEX IF NOT EXISTS idx_dunning_in_progress
    ON dunning_attempts (subscription_id, status)
    WHERE status = 'IN_PROGRESS';
