-- ─────────────────────────────────────────────────────────────────────────────
-- V78 — Enforce exactly-one-SUCCEEDED-attempt-per-intent at the DB level
--
-- The application-layer guard in PaymentAttemptServiceImpl.markSucceeded()
-- is a non-atomic count-then-update (TOCTOU): two concurrent callers can
-- both read count=0 and both proceed to write SUCCEEDED, resulting in a
-- duplicate charge.
--
-- This partial unique index is the authoritative safety net: the second
-- INSERT/UPDATE to SUCCEEDED for the same payment_intent_id will fail with
-- a unique_violation.  The service catches DataIntegrityViolationException
-- and translates it to the PaymentIntentException.alreadySucceeded() domain
-- exception, so clients receive a clean 409 rather than a 500.
-- ─────────────────────────────────────────────────────────────────────────────

CREATE UNIQUE INDEX uq_payment_attempts_one_succeeded
    ON payment_attempts (payment_intent_id)
    WHERE status = 'SUCCEEDED';
