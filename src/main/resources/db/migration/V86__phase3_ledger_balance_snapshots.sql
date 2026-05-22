-- =============================================================================
-- V86: Phase 3 — Ledger Balance Snapshots for Async Compaction
-- =============================================================================
-- Stores periodic debit/credit balance snapshots per ledger account.
-- Allows balance queries to sum only lines AFTER the snapshot entry rather
-- than scanning the full ledger_lines table from the beginning.
-- =============================================================================

CREATE TABLE IF NOT EXISTS ledger_balance_snapshots (
    id                  BIGSERIAL PRIMARY KEY,
    account_id          BIGINT        NOT NULL,
    snapshot_entry_id   BIGINT        NOT NULL,  -- max ledger_lines.entry_id included in this snapshot
    balance_debit       NUMERIC(19,4) NOT NULL DEFAULT 0,
    balance_credit      NUMERIC(19,4) NOT NULL DEFAULT 0,
    snapshotted_at      TIMESTAMP     NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_ledger_snapshot_account_entry UNIQUE (account_id, snapshot_entry_id)
);

CREATE INDEX IF NOT EXISTS idx_ledger_balance_snapshots_account_entry
    ON ledger_balance_snapshots (account_id, snapshot_entry_id DESC);
