-- P1-7: Add updated_at to dunning_attempts for staleness detection in the recovery service.
-- DEFAULT NOW() backfills all existing rows consistently.
ALTER TABLE dunning_attempts
    ADD COLUMN updated_at TIMESTAMP NOT NULL DEFAULT NOW();

-- Partial index for the recovery query that finds stale IN_PROGRESS V1 attempts with
-- no PI (Phase A crashed).  The WHERE clause mirrors DunningRecoveryService's
-- findStaleInProgressV1Attempts query exactly, keeping the index narrow.
CREATE INDEX idx_dunning_stale_inprogress
    ON dunning_attempts (updated_at)
    WHERE status = 'IN_PROGRESS'
      AND dunning_policy_id IS NULL
      AND pi_id IS NULL;
