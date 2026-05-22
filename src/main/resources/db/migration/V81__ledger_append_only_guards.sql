-- ─────────────────────────────────────────────────────────────────────────────
-- V81 — Upgrade ledger append-only trigger functions
--
-- V56 installed a single shared trigger function for both tables.  This migration
-- replaces it with two table-specific functions so that:
--
--   1. Error messages name the specific table ("ledger_entries is append-only" vs
--      "ledger_lines is append-only") rather than the generic table-name placeholder.
--
--   2. Each table function carries a clear SQLSTATE of 'P0001' (raise_exception)
--      so callers can programmatically detect the violation type.
--
--   3. The function names follow the convention: prevent_<table>_modification()
--      making them self-documenting in pg_proc and stack traces.
--
-- The original shared function (prevent_ledger_modification) is kept in place
-- so any code that references it directly (e.g. custom SQL tools) continues to
-- work.  The triggers are upgraded to use the new per-table functions.
--
-- Schema safety: CREATE OR REPLACE is idempotent; DROP TRIGGER IF EXISTS + CREATE
-- is safe for re-runs.  No data is modified; this is a metadata-only change.
-- ─────────────────────────────────────────────────────────────────────────────

-- ── ledger_entries: table-specific trigger function ───────────────────────────

CREATE OR REPLACE FUNCTION prevent_ledger_entries_modification()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION
            'ledger_entries is append-only: UPDATE is not allowed (id=%). '
            'Correct financial records via a REVERSAL entry.',
            OLD.id
            USING ERRCODE = 'raise_exception';
    END IF;

    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION
            'ledger_entries is append-only: DELETE is not allowed (id=%). '
            'Correct financial records via a REVERSAL entry.',
            OLD.id
            USING ERRCODE = 'raise_exception';
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- ── ledger_lines: table-specific trigger function ─────────────────────────────

CREATE OR REPLACE FUNCTION prevent_ledger_lines_modification()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION
            'ledger_lines is append-only: UPDATE is not allowed (id=%). '
            'Correct financial records via a REVERSAL entry on the parent ledger_entry.',
            OLD.id
            USING ERRCODE = 'raise_exception';
    END IF;

    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION
            'ledger_lines is append-only: DELETE is not allowed (id=%). '
            'Correct financial records via a REVERSAL entry on the parent ledger_entry.',
            OLD.id
            USING ERRCODE = 'raise_exception';
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

-- ── Replace triggers to use table-specific functions ─────────────────────────

DROP TRIGGER IF EXISTS trg_ledger_entries_immutable ON ledger_entries;
CREATE TRIGGER trg_ledger_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_entries_modification();

DROP TRIGGER IF EXISTS trg_ledger_lines_immutable ON ledger_lines;
CREATE TRIGGER trg_ledger_lines_immutable
    BEFORE UPDATE OR DELETE ON ledger_lines
    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_lines_modification();

-- ── Explicit documentation comment stored in the catalog ─────────────────────
COMMENT ON TABLE ledger_entries IS
    'Append-only double-entry journal. No UPDATE or DELETE ever. Corrections via REVERSAL entries only.';
COMMENT ON TABLE ledger_lines IS
    'Append-only ledger detail lines. No UPDATE or DELETE ever. Corrections via REVERSAL entries only.';
