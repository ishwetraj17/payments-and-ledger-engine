-- P5: durable per-attempt retry counter for retry budget enforcement.
-- retry_count is incremented in Phase A each time a crash-recovered IN_PROGRESS+piId
-- attempt re-enters the scheduler.  Attempts with retry_count >= 3 are dead-lettered
-- immediately instead of being requeued, preventing retry amplification storms.
ALTER TABLE dunning_attempts ADD COLUMN IF NOT EXISTS retry_count INT NOT NULL DEFAULT 0;

-- Sparse index: only useful when an attempt has been retried at least once.
CREATE INDEX IF NOT EXISTS idx_dunning_attempt_retry_count
    ON dunning_attempts (retry_count) WHERE retry_count > 0;
