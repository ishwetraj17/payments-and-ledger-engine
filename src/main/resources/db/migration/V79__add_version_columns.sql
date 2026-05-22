-- ─────────────────────────────────────────────────────────────────────────────
-- V79 — Add optimistic-locking version columns to financial mutable aggregates
--
-- Without a version column, two concurrent readers can both load a stale row,
-- both mutate it independently, and the second writer silently overwrites the
-- first writer's changes (lost-update anomaly).  JPA @Version turns every
-- UPDATE into:
--
--   UPDATE <table> SET ..., version = version + 1
--   WHERE id = ? AND version = <expected>
--
-- If the WHERE matches 0 rows, Hibernate throws OptimisticLockException and
-- the transaction rolls back before any partial change is committed.
--
-- DEFAULT 0 ensures all existing rows start at version 0 without any backfill
-- job.  The column is NOT NULL to prevent null-version logic in Hibernate.
--
-- Lock duration: ALTER TABLE … ADD COLUMN with a constant DEFAULT is
-- metadata-only in PostgreSQL 11+ (no full table rewrite, no ACCESS EXCLUSIVE
-- beyond the instant DDL update).  Safe for production with live traffic.
-- ─────────────────────────────────────────────────────────────────────────────

ALTER TABLE payments         ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE invoices         ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE credit_notes     ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment_attempts ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE dunning_attempts ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE disputes         ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE refunds_v2       ADD COLUMN version BIGINT NOT NULL DEFAULT 0;
