-- P4: Index to accelerate the recovery scan that finds stale INITIATED execution logs.
-- Without this index, the findByStateAndUpdatedAtBefore query performs a full table scan
-- as the log table grows.  The partial index only covers INITIATED rows — the smallest
-- subset, as most rows are SUCCESS or FAILED.

CREATE INDEX IF NOT EXISTS idx_dunning_exec_log_state_updated
    ON dunning_execution_log (updated_at)
    WHERE state = 'INITIATED';

COMMENT ON INDEX idx_dunning_exec_log_state_updated
    IS 'Partial index on INITIATED execution logs ordered by updated_at.  '
       'Used by the recovery service to find stale INITIATED rows without a full table scan.';
