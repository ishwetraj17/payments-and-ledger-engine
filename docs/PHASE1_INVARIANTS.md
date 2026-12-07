# Phase 1 Financial Integrity Invariants

These invariants are enforced by a combination of DB-level constraints, application logic, and startup validation. A violation of any CRITICAL invariant must page on-call immediately.

---

## I1 — Ledger Append-Only

**Claim:** No `UPDATE` or `DELETE` is ever executed on `ledger_entries` or `ledger_lines`.

**Enforcement:**
- PostgreSQL trigger `trg_ledger_entries_immutable` (function `prevent_ledger_entries_modification`) fires `BEFORE UPDATE OR DELETE` on `ledger_entries`, raises `P0001` with message `"ledger_entries is append-only: UPDATE/DELETE not allowed"`.
- PostgreSQL trigger `trg_ledger_lines_immutable` (function `prevent_ledger_lines_modification`) fires `BEFORE UPDATE OR DELETE` on `ledger_lines`, raises `P0001`.
- Startup validator (`FinancialInvariantValidator`) checks for both triggers at boot; aborts if either is missing.
- Migration: V81.

**Failure mode:** `DataIntegrityViolationException` with `P0001`. Treat any such exception from the ledger tables as a critical integrity incident.

---

## I2 — Single Reversal Per Ledger Entry

**Claim:** Each `ledger_entries` row can be reversed at most once.

**Enforcement:**
- Partial unique index `uq_ledger_entries_reversal_of` on `ledger_entries(reversal_of_entry_id) WHERE reversal_of_entry_id IS NOT NULL`.
- Application layer: `LedgerReversalServiceImpl` acquires `SELECT FOR UPDATE` on the original entry before checking `existsByReversalOfEntryId` — eliminates TOCTOU.
- `DataIntegrityViolationException` on `uq_ledger_entries_reversal_of` is caught and translated to `REVERSAL_ALREADY_EXISTS` (HTTP 409).
- Startup validator checks index exists at boot; aborts if missing.
- Metric: `integrity.reversal.conflict.total`.
- Migration: V77.

**Failure mode:** Two concurrent reversal requests → second one raises `unique_violation` on `uq_ledger_entries_reversal_of`.

---

## I3 — Exactly One Succeeded Payment Attempt Per Intent

**Claim:** For any `payment_intent_id`, at most one `payment_attempts` row has `status = 'SUCCEEDED'`.

**Enforcement:**
- Partial unique index `uq_payment_attempts_one_succeeded` on `payment_attempts(payment_intent_id) WHERE status = 'SUCCEEDED'`.
- `DataIntegrityViolationException` on this index translated to `PAYMENT_INTENT_ALREADY_SUCCEEDED` (HTTP 409).
- Startup validator checks index at boot.
- Migration: V78.

**Failure mode:** Two concurrent `markSucceeded` calls for same intent → second raises `unique_violation`.

---

## I4 — Optimistic Locking on All Mutable Financial Entities

**Claim:** Stale reads cannot overwrite committed state on `payments`, `invoices`, `credit_notes`, `payment_attempts`, `dunning_attempts`, `disputes`, `refunds_v2`.

**Enforcement:**
- JPA `@Version` column (`version BIGINT NOT NULL DEFAULT 0`) on all seven entities.
- `ObjectOptimisticLockingFailureException` raised by Hibernate on stale write attempt; translated to HTTP 409 by `GlobalExceptionHandler`.
- Metric: `integrity.optimistic.lock.failure.total`.
- Startup validator checks `version` column exists on all seven tables.
- Migration: V79.

**Failure mode:** Hibernate raises `OptimisticLockingFailureException` → caller retries or receives HTTP 409.

---

## I5 — DECIMAL(18,4) Precision on All Financial Amounts

**Claim:** All financial amount columns can represent amounts up to 14 digits with 4 decimal places (sub-cent precision). No silent truncation.

**Enforcement:**
- `ledger_lines.amount` widened from `DECIMAL(10,2)` to `DECIMAL(18,4)` (V77).
- `recon_reports.expected_total`, `actual_total` widened to `DECIMAL(18,4)` (V82).
- All service-layer arithmetic uses `BigDecimal.HALF_EVEN` at scale 4.
- PostgreSQL semantic test `PostgresSemanticIT.decimal18_4_subCentAmountsStoredExactly` proves round-trip without truncation.

**Failure mode:** Silent drift if a column remains at `DECIMAL(10,2)`. `FinancialInvariantValidator` does not check precision (structural, not behavioral); the only guard is correct migration application.

---

## I6 — Reconciliation Run-State Machine

**Claim:** A `recon_reports` row that completed (COMPLETED) is never re-run unless `forceRun=true`. A RUNNING run cannot be started twice for the same date.

**Enforcement:**
- `run_state` column with values `RUNNING`, `COMPLETED`, `FAILED` (V82, partial index `idx_recon_reports_run_state`).
- `ReconciliationService.runForDate` returns cached result for COMPLETED reports; re-runs FAILED reports; new dates start RUNNING with pessimistic write lock.
- `SERIALIZABLE` isolation on all recon transactions.
- Concurrent runs: `ReconConcurrencyIT` proves exactly one `ReconReport` row per date.
- Metric: `integrity.recon.mismatch.total`.

**Failure mode:** Concurrent concurrent run — one thread wins the FOR UPDATE, others see the RUNNING row and either wait or get a conflict exception.

---

## I7 — Distributed Lock Owner-Token Safety

**Claim:** Only the holder of a distributed lock — identified by `ownerToken = instanceId:threadId:uuid` — can release or extend that lock.

**Enforcement:**
- Lua RELEASE script: `GET key → compare → DEL` atomically. Returns 0 if owner mismatch.
- Lua EXTEND script: `GET key → compare → PEXPIRE` atomically. Returns 0 if owner mismatch.
- `DistributedLockConcurrencyIT.staleOwnerToken_cannotReleaseActiveLock` proves this in integration.
- `DistributedLockConcurrencyIT.extend_failsWhenLockExpiredAndReacquiredByAnotherOwner` proves TTL-expiry re-acquisition safety.

**Failure mode:** Stale process wakes after GC pause and tries to release → Lua returns 0 → lock remains with current owner.

---

## I8 — Fencing Token Monotonicity

**Claim:** Each acquisition of a distributed lock for the same resource yields a strictly higher fencing token than all previous acquisitions.

**Enforcement:**
- `FencingTokenService.generateToken` calls Redis `INCR` on `{env}:payments-ledger:fence:{resourceType}:{resourceId}`.
- Counter never resets — token is globally monotonic across all acquisitions.
- `DistributedLockConcurrencyIT.fencingTokens_strictlyMonotonic_sequentialAcquisitions` proves this over 10 sequential acquisitions.
- `DistributedLockConcurrencyIT.fencingTokens_concurrentAcquisitions_allDistinctAndPositive` proves all concurrent tokens are distinct.

**Failure mode:** Redis unavailable → `FencingTokenService.generateToken` throws `IllegalStateException` → `DistributedLockService.tryAcquire` rolls back the Redis lock and returns `FAILED_REDIS_UNAVAILABLE`.

---

## I9 — Idempotency Conflict Detection

**Claim:** A second request with the same idempotency key and different payload is permanently rejected.

**Enforcement:**
- `IdempotencyConflictDetector` classifies hash mismatches as `PERMANENT_FAILURE`.
- `IdempotencyService` stores key+hash in both Postgres (`idempotency_keys`) and Redis for fast lookup.
- Metric: `integrity.idempotency.conflict.total`.

**Failure mode:** Duplicate request with different payload → HTTP 422 `IDEMPOTENCY_KEY_CONFLICT`.

---

## I10 — Startup Invariant Validation

**Claim:** The application refuses to start on any PostgreSQL node that is missing the DB-level financial safety nets.

**Enforcement:**
- `FinancialInvariantValidator implements ApplicationRunner` checks:
  - Triggers: `trg_ledger_entries_immutable`, `trg_ledger_lines_immutable`
  - Indexes: `uq_ledger_entries_reversal_of`, `uq_payment_attempts_one_succeeded`
  - Version columns on all 7 financial tables
- Any violation throws `IllegalStateException` → Spring Boot startup fails.
- Non-PostgreSQL (H2, MySQL): validator warns and skips — allows test suites to run.
