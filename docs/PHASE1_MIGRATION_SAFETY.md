# Phase 1 Migration Safety

Documents the locking behavior, backward compatibility, and safety properties of migrations V77–V82.

---

## Guiding Principles

1. **Never lock a hot table for more than a few seconds** — use `CONCURRENTLY` for index creation on large tables.
2. **All DDL must be backward-compatible** with the previous application version for a safe rolling deploy.
3. **Never drop a column or index that the previous version references.**
4. **Widening a column type (smaller → larger precision) is always safe** — existing data remains representable.

---

## Migration Safety Analysis

### V77 — Ledger Correctness Hardening

**Operations:**
1. `ALTER TABLE ledger_entries DROP CONSTRAINT IF EXISTS ck_ledger_entry_type`
2. `ALTER TABLE ledger_entries ADD CONSTRAINT ck_ledger_entry_type CHECK (...)`
3. `DROP INDEX IF EXISTS idx_ledger_entries_reversal_of`
4. `CREATE UNIQUE INDEX uq_ledger_entries_reversal_of ON ledger_entries(reversal_of_entry_id) WHERE reversal_of_entry_id IS NOT NULL`
5. `ALTER TABLE ledger_lines ALTER COLUMN amount TYPE DECIMAL(18,4)`

**Lock analysis:**
- Operations 1–2: `AccessExclusiveLock` on `ledger_entries` for milliseconds (metadata-only change). Acceptable.
- Operation 3: `AccessExclusiveLock` on index; near-instant.
- **Operation 4:** `ShareLock` on `ledger_entries` for the duration of index build. For large tables (> 1M rows), this can take 10–60 seconds. **See zero-lock alternative in rollout strategy.**
- Operation 5: PostgreSQL DECIMAL widening is a metadata-only operation for widening-only changes (no data rewrite). Near-instant.

**Backward compatibility with pre-V77 code:**
- Old code never writes `entry_type = 'REVERSAL'` to ledger entries — it predates reversal support. The updated CHECK constraint is additive and safe.
- Old code doesn't reference `uq_ledger_entries_reversal_of` by name.
- Old code reads `ledger_lines.amount` — receiving DECIMAL(18,4) values is transparent to JDBC.

**Rollback safety:** If V77 fails mid-migration, ledger entries remain readable. The failed constraint can be retried after fixing the data.

---

### V78 — Payment Attempt Exactly-One-Succeeded

**Operations:**
1. `CREATE UNIQUE INDEX uq_payment_attempts_one_succeeded ON payment_attempts(payment_intent_id) WHERE status = 'SUCCEEDED'`

**Lock analysis:**
- **`ShareLock` on `payment_attempts`** for the duration of index build. For systems with high payment volume (> 1M rows), use `CONCURRENTLY`.

**Pre-flight data check:**
Before applying V78, verify no duplicate SUCCEEDED rows exist (which would cause the index creation to fail):
```sql
SELECT payment_intent_id, COUNT(*) as cnt
FROM payment_attempts
WHERE status = 'SUCCEEDED'
GROUP BY payment_intent_id
HAVING COUNT(*) > 1;
```
If any rows are returned, resolve the duplicates before applying V78.

**Backward compatibility:** Old code doesn't reference this index by name.

---

### V79 — Add Version Columns

**Operations:** `ALTER TABLE {7 tables} ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0`

**Lock analysis:**
- Adding a NOT NULL column with a default in PostgreSQL ≥ 11 is a metadata-only operation (no table rewrite). `AccessExclusiveLock` held for < 1ms per table.
- **Safe for zero-downtime deploy.**

**Backward compatibility:**
- Old code's `SELECT *` queries receive an extra `version` column. JDBC `ResultSet.getLong("version")` will work correctly. JPA entities without `@Version` simply ignore it.
- Old code's `UPDATE` statements do NOT include `WHERE version = ?` — they proceed normally. The column defaults to 0 for all existing rows; first Phase-1 code write sets it to 1 via `@Version`.

**Important:** Because old-code writes don't update the version column, after a rolling deploy there will be a window where some rows have `version = 0` (written by old pods) and some have `version > 0` (written by new pods). New-pod reads of old-pod writes will see `version = 0` and treat it as the initial state — this is correct behavior.

---

### V80 — Widen Decimal Precision

**Operations:** `ALTER COLUMN amount TYPE DECIMAL(18,4)` on `payment_intents_v2` and related tables.

**Lock analysis:** Same as V77 operation 5 — metadata-only widening, near-instant.

**Backward compatibility:** Widening from `DECIMAL(10,2)` to `DECIMAL(18,4)` is transparent to all JDBC reads. Old-code writes at `DECIMAL(10,2)` precision are stored at `DECIMAL(18,4)` precision, with trailing zeros.

---

### V81 — Ledger Append-Only Triggers

**Operations:**
1. `CREATE OR REPLACE FUNCTION prevent_ledger_entries_modification()`
2. `DROP TRIGGER IF EXISTS trg_ledger_entries_immutable`
3. `CREATE TRIGGER trg_ledger_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries`
4. Same for `ledger_lines`

**Lock analysis:**
- `CREATE FUNCTION` and `CREATE TRIGGER` require `AccessExclusiveLock` on the table for < 1ms. **Safe.**

**Backward compatibility:**
- Pre-Phase-1 code never mutates ledger entries (append-only was always the intent). Triggers are additive.
- **Risk:** If pre-Phase-1 code has any UPDATE on `ledger_entries` (e.g., a bug or an undiscovered code path), V81 will cause those writes to fail. Audit all code paths before applying.

---

### V82 — Recon Run State

**Operations:**
1. `ALTER TABLE recon_reports ADD COLUMN IF NOT EXISTS run_state VARCHAR(20)`
2. `ALTER TABLE recon_reports ADD COLUMN IF NOT EXISTS completed_at TIMESTAMP`
3. `ALTER TABLE recon_reports ADD COLUMN IF NOT EXISTS error_message TEXT`
4. `CREATE INDEX IF NOT EXISTS idx_recon_reports_run_state ON recon_reports(run_state) WHERE run_state = 'RUNNING'`
5. `ALTER COLUMN expected_total TYPE DECIMAL(18,4)`, same for `actual_total`

**Lock analysis:**
- Column additions (1–3): Near-instant.
- Index creation (4): `recon_reports` is small (one row per day); lock is negligible.
- Column widening (5): Near-instant.

**Backward compatibility:**
- Old code that reads `ReconReport` without mapping the new columns is unaffected.
- Old code that writes to `recon_reports` will set `run_state = NULL`. V82 does not add a NOT NULL constraint on `run_state` — the column is nullable. New code treats NULL `run_state` as FAILED and will re-run the report.

---

## Recommended Deployment Order

Apply migrations in numerical order: V77 → V78 → V79 → V80 → V81 → V82.

Do NOT reorder. V77 must precede V78 because they operate on different tables with no dependencies between them — but ordering them protects against partial failure scenarios where the database is left in a state the application cannot tolerate.

---

## Verifying Migration Idempotency

All operations in V77–V82 use `IF NOT EXISTS` or `IF EXISTS` guards, or `CREATE OR REPLACE`. Applying the migrations a second time (e.g., in a test environment with `flyway repair` and re-migration) is safe.

---

## Production Readiness Gates

Before each migration, confirm:

- [ ] No long-running transactions open on the target table (`SELECT pid, query, now() - xact_start FROM pg_stat_activity WHERE state = 'idle in transaction'`)
- [ ] Replication lag < 5s
- [ ] Application is not actively processing payments (or use CONCURRENTLY for V77/V78)
- [ ] A database backup exists from the last 24h
