-- V88: Add payload integrity checksum to outbox events.
-- NULL for pre-existing rows (verified only when non-null).

ALTER TABLE outbox_events
    ADD COLUMN IF NOT EXISTS payload_checksum VARCHAR(64);

COMMENT ON COLUMN outbox_events.payload_checksum
    IS 'Hex-encoded SHA-256 of the payload column at publish time. NULL for pre-V88 rows.';
