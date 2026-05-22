-- V90: Add hash chain columns to audit_entries for tamper-evidence.
-- previousHash links to the prior entry's entryHash; NULL for pre-V90 rows.

ALTER TABLE audit_entries
    ADD COLUMN IF NOT EXISTS previous_hash VARCHAR(64),
    ADD COLUMN IF NOT EXISTS entry_hash    VARCHAR(64);

COMMENT ON COLUMN audit_entries.previous_hash IS
    'entryHash of the preceding audit entry for this merchant, or GENESIS for the first. NULL for pre-V90 rows.';
COMMENT ON COLUMN audit_entries.entry_hash IS
    'SHA-256 digest of this entry''s content fields + previous_hash. NULL for pre-V90 rows.';
