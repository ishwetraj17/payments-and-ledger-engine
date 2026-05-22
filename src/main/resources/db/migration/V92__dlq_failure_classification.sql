-- V92: DLQ failure classification columns
-- Adds failure_class, reclassified_at, and retry_count to outbox and webhook DLQ tables.

ALTER TABLE dead_letter_messages
    ADD COLUMN IF NOT EXISTS failure_class   VARCHAR(32) DEFAULT 'UNKNOWN',
    ADD COLUMN IF NOT EXISTS reclassified_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS retry_count     INT NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_dlm_failure_class ON dead_letter_messages (failure_class);
CREATE INDEX IF NOT EXISTS idx_dlm_created_at    ON dead_letter_messages (created_at DESC);

ALTER TABLE webhook_dlq_entries
    ADD COLUMN IF NOT EXISTS failure_class   VARCHAR(32) DEFAULT 'UNKNOWN',
    ADD COLUMN IF NOT EXISTS reclassified_at TIMESTAMP;

CREATE INDEX IF NOT EXISTS idx_wdlq_failure_class ON webhook_dlq_entries (failure_class);
