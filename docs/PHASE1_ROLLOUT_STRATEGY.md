# Phase 1 Rollout Strategy

Step-by-step plan for deploying Phase 1 migrations and code changes to production without downtime.

---

## Prerequisites

- [ ] All Phase 1 unit tests pass (`mvn test`): 0 failures
- [ ] Staging environment has been deployed and `FinancialInvariantValidator` has passed startup on staging
- [ ] On-call engineer has been notified and is available during the migration window
- [ ] Database backups have been taken and verified restorable
- [ ] Rollback procedures have been rehearsed on staging

---

## Migration Overview

| Migration | What it does | Lock risk | Order |
|---|---|---|---|
| V77 | Fixes `entry_type` CHECK, adds `uq_ledger_entries_reversal_of`, widens `ledger_lines.amount` | Table lock on `ledger_entries` and `ledger_lines` during index creation | 1st |
| V78 | Adds `uq_payment_attempts_one_succeeded` | Table lock on `payment_attempts` | 2nd |
| V79 | Adds `version` column to 7 tables | Table lock on each (short — column add) | 3rd |
| V80 | Widens `DECIMAL` columns on payment_intents_v2 and related | Table lock per ALTER | 4th |
| V81 | Installs append-only triggers on `ledger_entries` and `ledger_lines` | Near-instant (trigger install) | 5th |
| V82 | Adds `run_state`, `completed_at`, `error_message` to `recon_reports`; widens precision | Table lock on `recon_reports` | 6th |

---

## Deployment Steps

### Step 1 — Pre-flight checks (30 min before deploy)

1. Confirm all pods are on the **current version** (pre-Phase-1 code).
2. Run `EXPLAIN` on `ledger_entries` and `payment_attempts` to estimate row counts — estimate lock duration.
3. Confirm read replica lag is < 5s (replication will be blocked during table locks).
4. Set feature flag `DISABLE_RECONCILIATION_SCHEDULER=true` in all environments to prevent recon from running during migration.

### Step 2 — Apply migrations (maintenance window: ~15 min)

Migrations run automatically on Flyway startup. Deploy **migration-only** by applying V77–V82 against the running database before deploying new code:

```bash
# Apply migrations without starting the application
./mvnw flyway:migrate -Dflyway.url=jdbc:postgresql://prod-db:5432/payments_ledger \
    -Dflyway.user=${DB_USER} -Dflyway.password=${DB_PASSWORD}
```

Expected lock windows:
- V77 `CREATE UNIQUE INDEX` on `ledger_entries`: ~seconds for small tables, ~minutes for large. **Monitor `pg_locks` during this step.**
- V78 `CREATE UNIQUE INDEX` on `payment_attempts`: similar.
- V79 `ALTER TABLE ... ADD COLUMN`: very fast (nullable column default 0).
- V80/V82 `ALTER COLUMN TYPE`: fast for DECIMAL widening (no data rewrite needed if widening only).

If table lock is unacceptable for `ledger_entries` or `payment_attempts` table size, see [Zero-Lock Alternative](#zero-lock-alternative-for-large-tables) below.

### Step 3 — Verify migrations applied

```sql
-- Confirm indexes exist
SELECT indexname FROM pg_indexes
WHERE indexname IN ('uq_ledger_entries_reversal_of', 'uq_payment_attempts_one_succeeded');

-- Confirm triggers exist
SELECT tgname FROM pg_trigger t JOIN pg_class c ON t.tgrelid = c.oid
WHERE c.relname IN ('ledger_entries', 'ledger_lines') AND NOT t.tgisinternal;

-- Confirm version columns exist
SELECT table_name, column_name FROM information_schema.columns
WHERE column_name = 'version' AND table_schema = current_schema();
```

Expected output: 2 indexes, 2 triggers, 7 version columns.

### Step 4 — Deploy Phase 1 application code

Standard rolling deploy. New code includes:
- `FinancialInvariantValidator` — validates the migrations applied in Step 2.
- `LedgerReversalServiceImpl` — now uses `findByIdForUpdate` (SELECT FOR UPDATE).
- `ReconciliationService` — run-state machine, new mismatch checks.
- `GlobalExceptionHandler` — optimistic lock metric.
- All 7 JPA entities with `@Version`.

**The new code will fail to start on H2 or if migrations are missing — that is intentional.**

Rolling deploy order: canary → 10% → 50% → 100%. Monitor for 5 minutes after each increment.

### Step 5 — Verify `FinancialInvariantValidator` passed on new pods

Check startup logs for:
```
[INVARIANT-VALIDATOR] All 2 trigger(s), 2 index(es), 7 version-column(s) verified OK.
```

If you see `CRITICAL VIOLATION`, the migration did not apply correctly. Do not proceed. See [Rollback](#rollback).

### Step 6 — Enable reconciliation scheduler

```bash
# Clear the feature flag set in Step 1
feature-flag-cli set DISABLE_RECONCILIATION_SCHEDULER false
```

Verify the first nightly recon run completes with `run_state = COMPLETED`.

---

## Zero-Lock Alternative for Large Tables

If `ledger_entries` or `payment_attempts` have > 10M rows, the `CREATE UNIQUE INDEX` in V77/V78 will hold a table lock for too long. Use the following two-phase approach:

**Phase A (before code deploy, no lock required):**
```sql
CREATE UNIQUE INDEX CONCURRENTLY uq_ledger_entries_reversal_of
    ON ledger_entries (reversal_of_entry_id)
    WHERE reversal_of_entry_id IS NOT NULL;

CREATE UNIQUE INDEX CONCURRENTLY uq_payment_attempts_one_succeeded
    ON payment_attempts (payment_intent_id)
    WHERE status = 'SUCCEEDED';
```

`CONCURRENTLY` requires no table lock and runs in the background. It takes longer but allows reads and writes to continue.

**Phase B (modify V77/V78 to skip index creation):**
Edit V77 and V78 to replace `CREATE UNIQUE INDEX` with `CREATE UNIQUE INDEX IF NOT EXISTS` — idempotent, will no-op since the index already exists.

**Note:** `FinancialInvariantValidator` checks for the index by name, not creation method — the concurrent index satisfies the check equally.

---

## Rollback

### If migrations fail mid-flight

Flyway migrations run in transactions where possible. If V77 fails partway, Flyway marks it as FAILED and prevents the application from starting.

```sql
-- Check Flyway state
SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 10;

-- If a migration is marked failed, fix the underlying issue and re-run after manual repair:
-- flyway repair (clears the failed row)
-- flyway migrate
```

### If new application code fails to start (`FinancialInvariantValidator` fails)

The application will refuse to start. This is correct behavior. Do not bypass with `SKIP_INVARIANT_VALIDATOR=true`. Fix the root cause:
- Re-apply missing migrations
- Verify the Postgres connection is pointing to the migrated database

### If rolling deploy produces HTTP 500s

Roll back to the previous image tag. The migrations (V77–V82) are backward-compatible with pre-Phase-1 application code:
- New indexes: harmless for old code (old code doesn't reference them in queries).
- New triggers: old code never mutates ledger entries, so triggers never fire.
- New columns (`version`, `run_state`, etc.): old code's `SELECT *` will receive extra columns; JPA ignores unknown columns.

---

## Monitoring During Rollout

| Metric / Log | Alert threshold | What to do |
|---|---|---|
| `integrity.reversal.conflict.total` | > 0 | Expected during migration — monitor rate |
| `integrity.optimistic.lock.failure.total` | > 0.1% of writes | Investigate contention |
| `integrity.recon.missing.ledger.entry.total` | > 0 | Investigate ledger posting |
| `[INVARIANT-VALIDATOR] CRITICAL VIOLATION` in logs | Any | Rollback immediately |
| `p99` latency on `/api/v1/ledger/reverse` | > 2× baseline | Possible lock contention from FOR UPDATE |
| Replication lag on read replicas | > 30s during migration | Pause migration, wait for replica to catch up |
