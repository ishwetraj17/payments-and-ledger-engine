-- Adds a distributed trace correlation ID to every dunning execution log row.
-- Null for rows created before P3; populated for all new rows.
ALTER TABLE dunning_execution_log
    ADD COLUMN IF NOT EXISTS execution_id VARCHAR(36);

COMMENT ON COLUMN dunning_execution_log.execution_id
    IS 'UUID correlation ID generated at Phase A; propagated through Phase B and Phase C for end-to-end traceability.';
