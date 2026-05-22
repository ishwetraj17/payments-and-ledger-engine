-- ─────────────────────────────────────────────────────────────────────────────
-- V77 — Ledger correctness hardening
--
-- Fixes three production-blocking defects:
--
-- 1. CHECK constraint on ledger_entries.entry_type never included REVERSAL
--    (added in application code by Phase 10 / V56 but the DB constraint was
--    never updated).  Every reversal attempt fails with a check_violation.
--    Fix: drop the old 4-value constraint and replace it with all valid enum
--    values from LedgerEntryType.
--
-- 2. No UNIQUE constraint on reversal_of_entry_id — concurrent reversal
--    requests can both pass the application-layer existsByReversalOfEntryId
--    check (TOCTOU) and both commit, producing two reversal entries for the
--    same original.  Fix: partial unique index (NULL rows are excluded from
--    uniqueness, so normal entries are unaffected).
--
-- 3. ledger_lines.amount is DECIMAL(10,2), which silently truncates amounts
--    from payment_intents_v2 (DECIMAL 18,4), causing systematic ledger drift.
--    Fix: widen to DECIMAL(18,4) — backward-compatible, no existing data is
--    affected (2-decimal-place values are representable in 4 decimal places).
-- ─────────────────────────────────────────────────────────────────────────────

-- ── 1. Fix entry_type CHECK constraint ───────────────────────────────────────

ALTER TABLE ledger_entries
    DROP CONSTRAINT IF EXISTS ck_ledger_entry_type;

ALTER TABLE ledger_entries
    ADD CONSTRAINT ck_ledger_entry_type CHECK (
        entry_type IN (
            'PAYMENT_CAPTURED',
            'REFUND_ISSUED',
            'REVENUE_RECOGNIZED',
            'SETTLEMENT',
            'DISPUTE_OPENED',
            'DISPUTE_WON',
            'CHARGEBACK_POSTED',
            'REVERSAL'
        )
    );

-- ── 2. Enforce single-reversal-per-entry at the DB level ──────────────────────
--
-- Partial unique index: NULL values are excluded, so non-reversal entries
-- (which have reversal_of_entry_id = NULL) can coexist freely.  Only two
-- reversal entries pointing at the same original will violate the constraint.

DROP INDEX IF EXISTS idx_ledger_entries_reversal_of;

CREATE UNIQUE INDEX uq_ledger_entries_reversal_of
    ON ledger_entries (reversal_of_entry_id)
    WHERE reversal_of_entry_id IS NOT NULL;

-- ── 3. Widen ledger_lines.amount to match payment_intents_v2 precision ────────
--
-- DECIMAL(10,2) → DECIMAL(18,4).  This is a safe widening; no stored value
-- loses precision.  The immutability trigger does NOT fire on DDL-level column
-- type changes (it only fires on DML UPDATE/DELETE), so this migration is safe.

ALTER TABLE ledger_lines
    ALTER COLUMN amount TYPE DECIMAL(18,4);
