# Phase 1 Concurrency Guarantees

Documents what is guaranteed, what is not, and the concurrency test that proves each guarantee.

---

## G1 — Ledger Reversal: At Most One Reversal Per Entry

**Guarantee:** Under any degree of concurrency, exactly zero or one reversal entry can exist for each original `ledger_entries` row.

**Mechanism:**
1. `LedgerReversalServiceImpl.reverse()` acquires `SELECT FOR UPDATE` on the original entry row via `LedgerEntryRepository.findByIdForUpdate()`.  Only one thread can hold this row-level write lock at a time.
2. Application-layer `existsByReversalOfEntryId` check is safe within the FOR UPDATE transaction.
3. DB-level partial unique index `uq_ledger_entries_reversal_of` is the last-resort safety net for concurrent requests from different pods.

**Isolation level:** `REPEATABLE_READ` on the reversal transaction.

**Proven by:** `LedgerReversalConcurrencyIT` — 20 threads race to reverse the same entry; exactly 1 succeeds, all others receive `REVERSAL_ALREADY_EXISTS`.

**What is NOT guaranteed:** If application code bypasses `LedgerReversalServiceImpl` and writes directly to `ledger_entries`, the trigger (I1) will fire, but the reversal uniqueness guard must be enforced by the calling code.

---

## G2 — Payment Success: At Most One SUCCEEDED Attempt Per Intent

**Guarantee:** Under any degree of concurrency, at most one `payment_attempts` row for a given `payment_intent_id` can have `status = 'SUCCEEDED'`.

**Mechanism:**
1. DB-level partial unique index `uq_payment_attempts_one_succeeded` enforces the constraint atomically.
2. Application-layer check (count-then-update) is a defense-in-depth optimization, not the authoritative guard.

**Isolation level:** Default (`READ_COMMITTED`) is sufficient — the unique constraint handles concurrent writes atomically.

**Proven by:** `PaymentAttemptSuccessConcurrencyIT` — 10 threads race to `markSucceeded` the same intent; exactly 1 succeeds, ≥8 receive `PAYMENT_INTENT_ALREADY_SUCCEEDED`.

---

## G3 — Credit Application: Applied Amount Never Exceeds Credit Balance

**Guarantee:** Under any degree of concurrency, the `used_amount` on a `credit_notes` row never exceeds its `amount`.

**Mechanism:**
1. `CreditNoteRepository.findAvailableByUserIdForUpdate()` acquires `SELECT FOR UPDATE` on the credit note row before reading `used_amount`.
2. The application-layer check and update are serialized within the same `REPEATABLE_READ` transaction.

**Proven by:** `CreditApplicationConcurrencyIT` — 10 threads race to apply the same credit to the same invoice; `used_amount` never exceeds `amount` in the final state.

**What is NOT guaranteed:** If the credit application is retried without re-loading the credit note (stale in-memory state), the in-memory check may permit an overage. The `SELECT FOR UPDATE` in the service prevents this for normal flows.

---

## G4 — Reconciliation: Exactly One Report Per Date

**Guarantee:** Under any degree of concurrency, exactly one `recon_reports` row exists per `report_date`, and its `mismatch_count` matches the number of associated `recon_mismatches` rows.

**Mechanism:**
1. `SELECT FOR UPDATE` on existing `ReconReport` row serializes concurrent re-runs.
2. Unique constraint on `report_date` prevents two NEW reports for the same date from being committed concurrently.
3. `SERIALIZABLE` isolation on all recon transactions prevents phantom reads.
4. Run-state machine (RUNNING → COMPLETED/FAILED) prevents a COMPLETED report from being overwritten.

**Proven by:** `ReconConcurrencyIT` — 10 threads race `runForDate()` for the same date; exactly 1 report row exists afterward, mismatch count matches DB rows.

---

## G5 — Distributed Lock: Mutual Exclusion

**Guarantee:** At any point in time, at most one node holds the distributed lock for a given `resourceType:resourceId` key.

**Mechanism:**
1. `SET key ownerToken NX PX ttlMs` — atomic Redis operation, only succeeds if key does not exist.
2. Lock TTL prevents indefinite hold if the holder crashes.
3. Lock contention is handled by `acquireWithRetry` with exponential backoff + jitter.

**What is NOT guaranteed:** Redis distributed locks are NOT linearizable. A node paused during TTL expiry may believe it still holds the lock while another node has acquired it. This is addressed by fencing tokens (G6).

**Proven by:** `DistributedLockConcurrencyIT.fencingTokens_concurrentAcquisitions_allDistinctAndPositive` — concurrent acquisition yields all-distinct tokens, proving mutual exclusion at token-generation time.

---

## G6 — Distributed Lock: Fencing Token Monotonicity

**Guarantee:** Each acquisition of the distributed lock for a resource yields a fencing token strictly greater than all previous tokens for that resource. Stale lock holders have lower tokens.

**Mechanism:**
1. `FencingTokenService.generateToken` calls Redis `INCR` on `{env}:payments-ledger:fence:{type}:{id}` — monotonically increasing, never reset.
2. Token generated immediately after lock acquisition — reflects the acquisition order.
3. Storage layer can reject writes with token < last committed token via `FencingTokenService.enforceTokenValidity`.

**Proven by:**
- `DistributedLockConcurrencyIT.fencingTokens_strictlyMonotonic_sequentialAcquisitions` — 10 sequential acquisitions yield strictly increasing tokens.
- `DistributedLockConcurrencyIT.fencingTokens_concurrentAcquisitions_allDistinctAndPositive` — 10 concurrent acquisitions yield all-distinct positive tokens.

---

## G7 — Distributed Lock: Stale Owner Cannot Steal Lock

**Guarantee:** A stale lock holder (whose TTL expired) cannot release or extend a lock now held by another owner.

**Mechanism:**
1. Lua RELEASE: `GET key → if value == ownerToken → DEL` — returns 0 on mismatch.
2. Lua EXTEND: `GET key → if value == ownerToken → PEXPIRE` — returns 0 on mismatch.
3. Both scripts execute atomically — no TOCTOU possible.

**Proven by:**
- `DistributedLockConcurrencyIT.staleOwnerToken_cannotReleaseActiveLock` — stale token release returns false.
- `DistributedLockConcurrencyIT.extend_failsWhenLockExpiredAndReacquiredByAnotherOwner` — extend returns false after TTL expiry and re-acquisition.

---

## G8 — Optimistic Locking: No Lost Updates on Financial Entities

**Guarantee:** On `payments`, `invoices`, `credit_notes`, `payment_attempts`, `dunning_attempts`, `disputes`, `refunds_v2`: a write with a stale `version` value is always rejected.

**Mechanism:**
1. JPA `@Version` generates `WHERE version = :expectedVersion` on all UPDATE statements.
2. If no rows are updated (version mismatch), Hibernate raises `ObjectOptimisticLockingFailureException`.
3. `GlobalExceptionHandler` translates to HTTP 409; `integrity.optimistic.lock.failure.total` increments.

**Proven by:** `LedgerReversalConcurrencyIT`, `PaymentConcurrencyIT`, `DunningConcurrencyIT` — concurrent writes result in exactly one committed outcome with correct version.

---

## G9 — Idempotency: Same Key, Same Payload → Same Result

**Guarantee:** A repeated request with the same idempotency key and same payload returns the same response without re-executing the operation.

**Mechanism:**
1. `IdempotencyFilter` intercepts all mutating requests.
2. Key + payload hash stored in `idempotency_keys` (Postgres) and Redis (fast path).
3. Payload hash mismatch → `PERMANENT_FAILURE` (HTTP 422).

**Proven by:** `IdempotencyServiceTest`, `WebhookConcurrencyIT`.

---

## Concurrency Test Coverage Matrix

| Invariant | IT Test | Threads | Barrier? | Result Verified |
|---|---|---|---|---|
| I2 — Single reversal | `LedgerReversalConcurrencyIT` | 20 | Yes | Exactly 1 succeeds |
| I3 — One succeeded | `PaymentAttemptSuccessConcurrencyIT` | 10 | Yes | Exactly 1 succeeds |
| Credit overage | `CreditApplicationConcurrencyIT` | 10 | Yes | used ≤ amount |
| Recon uniqueness | `ReconConcurrencyIT` | 10 | Yes | 1 report row |
| Lock mutual exclusion | `DistributedLockConcurrencyIT` | 10 | Yes | All tokens distinct |
| Fencing monotonic | `DistributedLockConcurrencyIT` | Sequential | No | Each token > previous |
| Stale owner | `DistributedLockConcurrencyIT` | 1+stale | No | Release returns false |
| Dispute concurrency | `DisputeConcurrencyIT` | N | Yes | No double-post |
| Dunning concurrency | `DunningConcurrencyIT` | N | Yes | No duplicate execution |
| Webhook storm | `WebhookConcurrencyIT` | N | Yes | Deduplication holds |
| Subscription renewal | `SubscriptionConcurrencyIT` | N | Yes | One renewal committed |
| Refund cap | `RefundConcurrencyIT` | N | Yes | refund ≤ captured |
