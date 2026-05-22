-- ─────────────────────────────────────────────────────────────────────────────
-- V80 — Widen DECIMAL(10,2) columns to DECIMAL(18,4) for sub-paisa precision
--
-- Three columns are still DECIMAL(10,2) while the rest of the billing system
-- operates at DECIMAL(18,4) (see V77 for ledger_lines, and payment_intents_v2
-- which has used DECIMAL(18,4) since V13).  The mismatch causes:
--
--   - invoices.total_amount: truncation when PaymentIntent.amount (18,4) is
--     copied into the invoice, silently losing sub-paisa amounts.
--   - credit_notes.amount / used_amount: balance arithmetic (amount - used)
--     loses precision, potentially allowing credit overrun by rounding error.
--
-- DECIMAL widening is always backward-compatible: existing 2-decimal values
-- are exactly representable at 4 decimal places (e.g. 1000.50 → 1000.5000).
-- No stored value is changed; only the allowed precision is increased.
--
-- Also widen payments.amount for consistency: captured/refunded/disputed_amount
-- are already DECIMAL(18,4) while amount itself was still DECIMAL(10,2), which
-- could silently truncate amounts > 99,999,999.99.
--
-- Lock duration: column type widening in PostgreSQL is a metadata-only change
-- when the new type is binary-compatible (NUMERIC widening is not strictly
-- binary-compatible, so PostgreSQL rewrites the table).  Schedule this during
-- a maintenance window or use pg_repack for zero-downtime on large tables.
-- ─────────────────────────────────────────────────────────────────────────────

-- invoices: the authoritative total used by payment intent creation
ALTER TABLE invoices     ALTER COLUMN total_amount TYPE DECIMAL(18,4);

-- credit_notes: amount (full credit value) and used_amount (consumed portion)
ALTER TABLE credit_notes ALTER COLUMN amount       TYPE DECIMAL(18,4);
ALTER TABLE credit_notes ALTER COLUMN used_amount  TYPE DECIMAL(18,4);

-- payments: base amount column, now consistent with the DECIMAL(18,4)
-- captured/refunded/disputed_amount columns added in Phase 11
ALTER TABLE payments     ALTER COLUMN amount        TYPE DECIMAL(18,4);
