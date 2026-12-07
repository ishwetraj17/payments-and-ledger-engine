-- Keep compaction checkpoints separate from the daily reporting snapshots
-- created in V30; both features previously targeted the same table name.
CREATE TABLE ledger_balance_compaction_snapshots (
    id                  BIGSERIAL PRIMARY KEY,
    account_id          BIGINT        NOT NULL,
    snapshot_entry_id   BIGINT        NOT NULL,
    balance_debit       NUMERIC(19,4) NOT NULL DEFAULT 0,
    balance_credit      NUMERIC(19,4) NOT NULL DEFAULT 0,
    snapshotted_at      TIMESTAMP     NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_ledger_compaction_snapshot_account_entry
        UNIQUE (account_id, snapshot_entry_id)
);

CREATE INDEX idx_ledger_compaction_snapshots_account_entry
    ON ledger_balance_compaction_snapshots (account_id, snapshot_entry_id DESC);
