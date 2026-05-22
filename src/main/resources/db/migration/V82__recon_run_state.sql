-- ─────────────────────────────────────────────────────────────────────────────
-- V82 — Reconciliation run-state tracking
--
-- Makes reconciliation idempotent and replay-safe.
--
-- Problem: ReconciliationService.runForDate() currently overwrites any existing
-- report unconditionally.  Concurrent invocations for the same date interleave
-- their deleteAll + saveAll cycles, producing a corrupted mismatch table.  A
-- re-run that fails mid-way leaves the report in an indeterminate state with no
-- record of the failure.
--
-- Solution: add run_state and completed_at to recon_reports so the service can:
--   1. Detect an in-progress run (RUNNING) and skip to avoid double processing.
--   2. Detect a completed run (COMPLETED) and return the cached result without
--      re-scanning when forceRun = false.
--   3. Mark a run FAILED with an error message when an exception escapes.
--   4. Expose completed_at for SLA monitoring queries.
--
-- Back-fill: existing rows get run_state = 'COMPLETED' — they were persisted
-- by a successful run so COMPLETED is the correct retroactive state.
--
-- New mismatch types for ledger cross-check and stale dunning detection are
-- enforced at application level (no DB CHECK on this open enum column).
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE recon_reports
    ADD COLUMN IF NOT EXISTS run_state   VARCHAR(16)  NOT NULL DEFAULT 'COMPLETED',
    ADD COLUMN IF NOT EXISTS completed_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS error_message TEXT;

-- Back-fill: all rows that exist are COMPLETED
UPDATE recon_reports SET run_state = 'COMPLETED' WHERE run_state = 'COMPLETED';

-- Index to efficiently query in-progress or failed runs
CREATE INDEX IF NOT EXISTS idx_recon_reports_run_state
    ON recon_reports (run_state)
    WHERE run_state IN ('RUNNING', 'FAILED');

-- Widen totals from DECIMAL(14,2) to DECIMAL(18,4) to match the rest of the system
ALTER TABLE recon_reports
    ALTER COLUMN expected_total TYPE DECIMAL(18,4),
    ALTER COLUMN actual_total   TYPE DECIMAL(18,4);
