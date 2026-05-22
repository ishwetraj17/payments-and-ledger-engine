# Phase 1 Failure Matrix

Maps every failure mode, its detection mechanism, observable symptom, and required operator response.

---

## F1 — Duplicate Ledger Reversal

| Field | Value |
|---|---|
| **Trigger** | Two concurrent reversal requests for the same `ledger_entries` row |
| **Detection** | PostgreSQL `unique_violation` on `uq_ledger_entries_reversal_of` |
| **Observable symptom** | HTTP 409 `REVERSAL_ALREADY_EXISTS` on second caller; `integrity.reversal.conflict.total` counter increments |
| **Application response** | `LedgerReversalServiceImpl` catches `DataIntegrityViolationException`, returns 409 |
| **Operator response** | Monitor: alert if `integrity.reversal.conflict.total` rate > 0. Each increment is a legitimate concurrent collision — no data corruption. Investigate if rate is sustained (indicates upstream retry misconfiguration). |
| **Data corruption risk** | None — DB constraint prevents both from committing |

---

## F2 — Duplicate Payment Success

| Field | Value |
|---|---|
| **Trigger** | Two concurrent `markSucceeded` calls for the same `payment_intent_id` |
| **Detection** | PostgreSQL `unique_violation` on `uq_payment_attempts_one_succeeded` |
| **Observable symptom** | HTTP 409 `PAYMENT_INTENT_ALREADY_SUCCEEDED` on second caller |
| **Application response** | `PaymentAttemptServiceImpl` catches `DataIntegrityViolationException`, returns 409 |
| **Operator response** | Alert if this fires more than occasionally — suggests gateway sending duplicate webhooks or retry misconfiguration. |
| **Data corruption risk** | None |

---

## F3 — Optimistic Lock Conflict (Stale Write)

| Field | Value |
|---|---|
| **Trigger** | Two transactions read an entity at the same `version`, both attempt to write |
| **Detection** | Hibernate raises `ObjectOptimisticLockingFailureException` |
| **Observable symptom** | HTTP 409 response; `integrity.optimistic.lock.failure.total` increments |
| **Application response** | `GlobalExceptionHandler.handleOptimisticLockingFailure` translates to HTTP 409 |
| **Operator response** | Alert if rate exceeds ~1% of write requests — indicates excessive contention. Consider adding pessimistic locks for the hot path. |
| **Data corruption risk** | None — Hibernate prevents the stale write |

---

## F4 — Ledger Append-Only Trigger Violation

| Field | Value |
|---|---|
| **Trigger** | Any `UPDATE` or `DELETE` attempted on `ledger_entries` or `ledger_lines` |
| **Detection** | PostgreSQL raises `P0001` from trigger |
| **Observable symptom** | `DataIntegrityViolationException` in application logs with message containing "append-only" |
| **Application response** | Exception propagates; transaction is rolled back |
| **Operator response** | **PAGE ON-CALL IMMEDIATELY.** This indicates a bug in application code that attempted mutation of immutable ledger data. Audit all recent deployments. |
| **Data corruption risk** | None — trigger prevents the mutation from committing. The attempt itself is the incident. |

---

## F5 — Missing DB-Level Financial Guard (Startup)

| Field | Value |
|---|---|
| **Trigger** | Node starts without required triggers, indexes, or version columns (missed Flyway migration) |
| **Detection** | `FinancialInvariantValidator` queries `pg_trigger`, `pg_indexes`, `information_schema.columns` |
| **Observable symptom** | Spring Boot startup fails with `IllegalStateException: Financial invariant check FAILED` |
| **Application response** | JVM exits with non-zero code |
| **Operator response** | Apply missing Flyway migrations (V77–V82) then restart. Do not bypass the validator. |
| **Data corruption risk** | The node never serves traffic — no corruption possible. |

---

## F6 — Reconciliation MISSING_LEDGER_ENTRY

| Field | Value |
|---|---|
| **Trigger** | A `CAPTURED` payment exists but no `PAYMENT_CAPTURED` ledger entry was posted |
| **Detection** | `ReconciliationService` check (e): `findByReferenceTypeAndReferenceId(PAYMENT, paymentId)` returns empty |
| **Observable symptom** | `ReconMismatch` with type `MISSING_LEDGER_ENTRY` and status `REQUIRES_MANUAL_REVIEW`; `integrity.recon.missing.ledger.entry.total` increments |
| **Application response** | Mismatch recorded; recon report completes with FAILED state if any mismatch exists |
| **Operator response** | Investigate ledger posting path for the payment. Re-post the ledger entry manually using the repair action `LedgerSnapshotRebuildAction` if the payment is verified correct. |
| **Data corruption risk** | Revenue understatement until corrected. |

---

## F7 — Reconciliation STALE_INITIATED_DUNNING

| Field | Value |
|---|---|
| **Trigger** | A `DunningExecutionLog` row remains in `INITIATED` state beyond the stale threshold (configurable, default 2h) |
| **Detection** | `ReconciliationService` check (f): `findByStateAndUpdatedAtBefore(INITIATED, staleThreshold)` |
| **Observable symptom** | `ReconMismatch` type `STALE_INITIATED_DUNNING`; `integrity.recon.stale.dunning.total` increments |
| **Application response** | Mismatch recorded with status `REQUIRES_MANUAL_REVIEW` |
| **Operator response** | Investigate the stale execution log. If the dunning action was actually executed, mark as `AUTO_RESOLVED`. If not, re-trigger. |
| **Data corruption risk** | Missed dunning attempt — potential revenue loss if uncorrected. |

---

## F8 — Stale Redis Lock Owner Attempts Release

| Field | Value |
|---|---|
| **Trigger** | Process A acquired a lock, paused (GC, network), TTL expired, process B acquired; A resumes and calls release |
| **Detection** | Lua RELEASE script: `GET key → compare → returns 0` (owner mismatch) |
| **Observable symptom** | `lockService.releaseByKeyAndOwner` returns `false`; log line `[LOCK-RELEASE] deleted=false` |
| **Application response** | `LockHandle.close()` calls `releaseByKeyAndOwner`; false return is logged, not thrown |
| **Operator response** | No immediate action. Log a warning if `lockOwnerToken` in MDC doesn't match expected. Investigate if this correlates with business data inconsistency. |
| **Data corruption risk** | Possible if process A resumed and wrote without checking fencing token. All writes MUST enforce fencing token monotonicity. |

---

## F9 — Fencing Token Rejected on Write

| Field | Value |
|---|---|
| **Trigger** | Process A resumed after GC pause and attempted a DB write with a lower fencing token than B's committed token |
| **Detection** | Storage layer calls `FencingTokenService.enforceTokenValidity`; raises `StaleOperationException` |
| **Observable symptom** | HTTP 409 `StaleOperationException` |
| **Application response** | Write rejected; caller must re-acquire lock and retry |
| **Operator response** | Alert if frequency is high — indicates long GC pauses or slow processing within lock window. |
| **Data corruption risk** | None — fencing token check prevents split-brain write |

---

## F10 — Idempotency Key Conflict

| Field | Value |
|---|---|
| **Trigger** | Client re-sends request with same idempotency key but different payload hash |
| **Detection** | `IdempotencyConflictDetector` marks as `PERMANENT_FAILURE` |
| **Observable symptom** | HTTP 422 `IDEMPOTENCY_KEY_CONFLICT`; `integrity.idempotency.conflict.total` increments |
| **Application response** | Permanent rejection; original operation result is not affected |
| **Operator response** | Investigate client if conflict rate is elevated — may indicate a client bug generating collisions. |
| **Data corruption risk** | None |

---

## F11 — Recon Run Concurrent Collision

| Field | Value |
|---|---|
| **Trigger** | Two scheduler instances attempt `runForDate(date)` simultaneously |
| **Detection** | `SELECT FOR UPDATE` on `ReconReport` row + unique constraint on `report_date` |
| **Observable symptom** | One run completes; other gets `DataIntegrityViolationException` or waits for the lock then returns idempotent result |
| **Application response** | Second run either returns cached COMPLETED result or retries after lock acquisition |
| **Operator response** | No action required — this is expected behavior in multi-node deployments. Monitor for both schedulers failing simultaneously. |
| **Data corruption risk** | None — exactly one report per date guaranteed |
