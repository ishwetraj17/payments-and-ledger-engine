-- P4: Add lease_expires_at to dunning_attempts.
-- Each IN_PROGRESS claim sets a lease timestamp so that when a scheduler node crashes,
-- the recovery service can detect the dead node once the lease expires and safely re-queue
-- the attempt for the next scheduler cycle.  A live node always has a valid (future) lease.

ALTER TABLE dunning_attempts
    ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMP;

-- Partial index accelerates the recovery query that scans for expired leases.
CREATE INDEX IF NOT EXISTS idx_dunning_attempt_lease_expires
    ON dunning_attempts (lease_expires_at)
    WHERE status = 'IN_PROGRESS';

COMMENT ON COLUMN dunning_attempts.lease_expires_at
    IS 'Lease expiry timestamp set when an attempt transitions to IN_PROGRESS. '
       'If the processing node crashes, the lease expires and the recovery service '
       'can safely re-queue the attempt on the next scheduler cycle.  '
       'Null for attempts created before P4 and for attempts in non-IN_PROGRESS states.';
