# Architecture Audit — Phase 0 & Phase 1 Hardening

**Repository:** `payments-and-ledger-engine`  
**Base package:** `com.firstclub`  
**Stack:** Spring Boot 3.4.3 · Spring Framework 6.x · Java 17 · JPA/Hibernate · PostgreSQL (prod) · H2 (dev) · Redis  
**Audit date:** 2026-05-19  
**Cumulative unit tests after Phase 0 + P1-1:** 196  

---

## 1. Executive Summary

### What this platform does

A multi-tenant subscription billing and payments monolith. Merchants onboard via the admin API; their customers subscribe to plans, are billed on renewal cycles, and can pay via payment intents routed through an external gateway. The platform manages:

- Subscription lifecycle (ACTIVE → PAST_DUE → SUSPENDED → CANCELLED)
- Invoice creation, credit application, discount application, and tax calculation
- Payment intents with risk scoring, gateway routing, and reconciliation
- Double-entry ledger (immutable journal entries)
- Deferred revenue recognition (scheduled ledger postings)
- Dunning (retry schedules after failed renewal charges)
- Outbox-based event publishing and domain event log
- Projection rebuilding for reporting aggregates
- Integrity checkers for financial invariant verification
- API key–based merchant authentication alongside JWT-based user auth

### Architecture style

Single deployable Spring Boot monolith. All bounded contexts (billing, dunning, ledger, payments, risk, merchant, subscription, catalog, customer, support, integrity, reporting) live in one WAR/JAR. There is no message broker — intra-service calls are synchronous method invocations; cross-context durability goes through a DB outbox table (`domain_events`). The scheduler (`@Scheduled`) drives all batch processes (renewals, dunning, revenue recognition, snapshots). Multi-pod deployments rely on PostgreSQL advisory locks (`pg_try_advisory_xact_lock`) via `SchedulerLockService` for singleton-batch enforcement.

### Critical financial invariants

1. A subscription must be charged **at most once per billing period**.
2. Every successful gateway charge must produce an `onPaymentSucceeded` ledger commit in the same durable transaction.
3. Ledger entries are **immutable** — once posted they cannot be modified or deleted (enforced by `ImmutableLedgerGuard`).
4. Every ledger entry must balance (sum of DEBITs == sum of CREDITs for the entry).
5. No JDBC connection may be held across an external gateway call.
6. Refund locks must be owner-validated before release (no foreign-lock deletion via plain `DEL`).

### Operational model

- `RenewalScheduler` — every 5 minutes, `@Scheduled(fixedRate = 300_000, initialDelay = 60_000)`, advisory-locked, processes all subscriptions with elapsed `next_renewal_at`.
- `DunningScheduler` (V1) — fixed-rate, processes legacy dunning attempts.
- `DunningSchedulerV2` — fixed-rate, processes V2 dunning attempts with `SKIP LOCKED` (multi-pod safe).
- `RevenueRecognitionScheduler` — daily cron (01:00), posts PENDING recognition schedules whose `recognition_date` ≤ today.
- `DailySnapshotScheduler` — daily, snapshots projection state.
- All schedulers use `PrimaryOnlySchedulerGuard` (primary-pod check) then `SchedulerLockService` (advisory lock) before doing work.

### Transaction model

Spring `@Transactional` (default READ_COMMITTED on PostgreSQL). The core rule: **gateway calls must never execute inside an open database transaction**. After Phase 0 + P1-1:

- `PaymentIntentV2ServiceImpl.confirmPaymentIntent` — NOT_SUPPORTED + Phase A/B/C split ✅
- `RenewalService.processRenewal` — NOT_SUPPORTED + Phase A/B/C split ✅
- `DunningService.processDueAttempts` — **still @Transactional with gateway inside** ❌ (P1-2 target)
- `DunningServiceV2Impl.processSingleV2Attempt` — **gateway call inside outer @Transactional** ❌ (P1-3 target)

### Concurrency model

- **Advisory locks** (`pg_try_advisory_xact_lock`): xact-scoped, held for the lifetime of the enclosing Spring transaction. Used by `SchedulerLockService.tryAcquireForBatch()`. Requires an active transaction.
- **Redis distributed locks** (`DistributedLockService`): Lua-based owner-validated acquire/release. Used for refund idempotency. Falls back gracefully when Redis is unavailable (returns `FAILED_REDIS_UNAVAILABLE`).
- **SKIP LOCKED** (DunningV2): `findDueForProcessingWithSkipLocked()` partitions attempt rows across scheduler pods.
- **Optimistic locking**: limited use; most entities rely on the DB lock or Redis lock.
- **Idempotency**: `IdempotencyFilter` + `IdempotencyService` + `RedisIdempotencyStore` — Redis-fast-path, DB-authoritative, per-merchant key namespace.

---

## 2. Phase 0 Completed Hardening

### 2.1 PII Encryption Fail-Fast (`EncryptedStringConverter`)

**Original risk:** `EncryptedStringConverter` contained a hardcoded `DEV_FALLBACK_KEY_B64` constant. The no-arg JPA constructor silently fell back to this key when the `PII_ENC_KEY` environment variable was absent. Production deployments without the env var would silently encrypt PII with a well-known dev key readable by anyone with the source.

**Root cause:** No-arg constructor (required by JPA attribute converter contract) had no guard; it called a helper that returned the fallback instead of throwing. The fallback was present "for dev convenience" but was never removed before the code reached a production-grade state.

**Implementation approach:**
- `EncryptedStringConverter.java`: removed `DEV_FALLBACK_KEY_B64` constant entirely. No-arg constructor now calls `requirePiiEncKey()` which throws `IllegalStateException` if `PII_ENC_KEY` is absent or blank. Package-private key-injection constructor also throws on null/blank.
- `StartupValidationRunner.java`: updated stale warn message (previously said "using insecure dev fallback key").
- `EncryptedStringConverterTest.java`: migrated to `TEST_KEY_B64` explicit key; added null/blank/no-arg fail-fast tests; added cross-key isolation test.

**Transaction implications:** None. The converter fires at JPA attribute conversion time (before/after any SQL), but the fail-fast check at no-arg construction fires at JPA initialization time — before the web server starts. No transaction involved.

**Concurrency implications:** None. The key is read once from the environment at construction and stored as a final field.

**Rollback implications:** Deploying to an environment without `PII_ENC_KEY` set will cause the application to refuse to start (JPA fails to initialize the entity manager). This is safe — better to fail fast than to silently use the wrong key.

**Tests added:** `EncryptedStringConverterTest` — null/blank/no-arg fail-fast cases, cross-key isolation case. Cumulative: 30 tests.

**Residual risks:** None introduced. If `PII_ENC_KEY` rotates, existing ciphertext encrypted with the old key becomes unreadable. Key rotation must be done with a migration job that re-encrypts all PII columns before switching the env var. No such migration tooling exists yet.

---

### 2.2 Refund Distributed Lock Owner-Validation (`RefundServiceV2Impl`)

**Original risk:** `RefundServiceV2Impl.processRefund()` used bespoke Redis lock/unlock logic with `StringRedisTemplate`. The unlock was a plain `DEL lockKey` without ownership validation. If the lock TTL expired during processing and another thread or pod reacquired the lock, the original thread's finally-block `DEL` would delete the new owner's lock, leaving the critical section unprotected.

**Root cause:** The bespoke `tryAcquireRedisLock`/`releaseRedisLock` methods did not use an owner token. `DEL` is atomic but not ownership-conditional. The correct pattern requires a Lua script: `if get(key) == token then del(key) end`.

**Implementation approach:**
- Removed `StringRedisTemplate` and `RedisKeyFactory` injections.
- Replaced with `DistributedLockService.tryAcquire(resourceType, resourceId, ttl)` returning a `LockHandle`.
- `LockHandle.close()` executes the Lua release-if-owner script — the close target was registered as a `Runnable` on handle construction.
- Key namespace shifted from `refund:lock:{id}` to `lock:refund:{id}` (the platform `RedisKeyFactory` convention). Safe during rolling deploy because the DB-level duplicate-refund guard remains authoritative.

**Transaction implications:** The Redis lock is acquired before the database transaction begins and released in a finally block after the transaction commits/rolls back. This avoids holding the lock inside the transaction scope longer than necessary.

**Concurrency implications:** With owner-validated Lua release, a GC-paused or network-partitioned thread that outlives its lock TTL will not destroy the successor owner's lock when it resumes. Fencing tokens from `LockHandle.getFenceToken()` are available for downstream storage-level rejection of stale writes.

**Rollback implications:** If the DB transaction rolls back, the Redis lock is released in the finally block regardless. No double-refund risk because the DB transaction rolling back means no refund record was committed.

**Tests added:** `RefundServiceV2Test` + `RefundServiceV2MutationTest` — replaced Redis mocks with `DistributedLockService` mock; verified `LockHandle.close()` Runnable invocation; added Redis-unavailable default lenient stub. Cumulative: 65 tests.

**Residual risks:** If Redis is down, `tryAcquire` returns `FAILED_REDIS_UNAVAILABLE` and the refund request is rejected. This is intentional — better to temporarily reject refunds than to allow concurrent processing without a lock. The DB-level refund idempotency guard (duplicate refund check) still applies.

---

### 2.3 Ledger `findAll()` OOM Fix (`LedgerService`)

**Original risk:** `LedgerService.getBalances()` called `lineRepository.findAll()` — a no-arg Spring Data method that loads every ledger line (journal entry line) into heap. As the ledger grows, this is an unbounded OOM risk that grows linearly with transaction volume.

**Root cause:** The original implementation iterated all lines in memory to compute per-account sums. Double-entry ledgers accumulate lines indefinitely — there is no archival or truncation.

**Implementation approach:**
- `LedgerService.getBalances()`: replaced `lineRepository.findAll()` with per-account `lineRepository.sumByAccountIdAndDirection(account.getId(), direction)` — 2×numAccounts SUM queries. Bounded by chart-of-accounts size, not by line count.
- `LedgerService.getAccountBalanceByCode()`: replaced `findAll()` with two targeted SUM queries.
- `LedgerService.buildAccountNameMapFromLines()`: replaced N+1 `findById` loop with `accountRepository.findAllById(accountIds)` batch lookup (1 query for the set of referenced accounts).

**Transaction implications:** All methods remain `@Transactional(readOnly = true)`. The SUM queries execute within the same read transaction.

**Concurrency implications:** SUM queries are snapshot-consistent within the transaction. Under READ_COMMITTED, concurrent commits to ledger lines after the transaction starts will not be visible. This is acceptable for balance queries; reconciliation runs should use REPEATABLE_READ if strict point-in-time consistency is needed.

**Rollback implications:** Read-only — no rollback path. If the query fails mid-execution the transaction is abandoned; no partial state is committed.

**Tests added:** `LedgerServiceTest` — added 5-test `GetBalances` nested class; updated `GetAccountBalance` to stub SUM queries and verify `findAll` is never called; updated `GetEntry` to use `findAllById` stub. Cumulative: 88 tests.

**Residual risks:** `getBalances()` still issues `accountRepository.findAll()` for the account list (chart of accounts). This is bounded by chart-of-accounts size, which grows slowly, but could become an issue if accounts are created programmatically at scale. Consider paginating if account count exceeds ~10,000.

---

### 2.4 PaymentIntentV2 Gateway-in-Transaction Fix (`PaymentIntentV2ServiceImpl.confirmPaymentIntent`)

**Original risk:** `confirmPaymentIntent()` held a `@Transactional` context (inherited from the class-level annotation) during the call to `gatewayCallService.submitPayment()`. A JDBC connection was held for the full duration of the gateway round-trip, which can be seconds to tens of seconds under load. Connection pool exhaustion under concurrent payment confirmations would cause cascading failures.

**Root cause:** Class-level `@Transactional` annotation applies to all public methods unless overridden. The gateway call was written inside the same logical block as the pre-gateway DB writes.

**Implementation approach:**
- `confirmPaymentIntent` annotated with `@Transactional(propagation = NOT_SUPPORTED)` — overrides the class-level `@Transactional`, suspending any ambient transaction.
- Phase A: `TransactionTemplate` (default REQUIRED propagation) wraps all pre-gateway logic — risk check, attempt creation, intent status advance to PROCESSING. Commits before returning `PhaseAResult`.
- Phase B: `gatewayCallService.submitPayment()` executes with no DB connection held.
- Phase C: `TransactionTemplate` with `PROPAGATION_REQUIRES_NEW` wraps gateway outcome persistence — attempt status, intent status, `PaymentOutcomeReconciler`, domain event. Returns `PaymentIntentV2ResponseDTO`.
- `PhaseAResult` is a private record carrying the detached `intent` and `attempt` entities. In Phase C, `save()` on these detached entities triggers Hibernate `merge()` in Phase C's new session.

**Transaction implications:** Phase A commits atomically before gateway. Phase C commits atomically after gateway. A JVM crash between Phase A commit and Phase C start leaves the intent in PROCESSING state — `PaymentOutcomeReconciler` detects this and replays the outcome on the next reconciliation run.

**Concurrency implications:** Concurrent `confirmPaymentIntent` calls for the same intent are guarded by the Phase A status advance to PROCESSING — a second concurrent call would find the intent in PROCESSING and fail fast with a conflict error before reaching the gateway.

**Rollback implications:** If Phase C fails, the gateway charge is orphaned. `PaymentOutcomeReconciler` is responsible for detecting PROCESSING intents with a known gateway result and re-applying Phase C. If Phase B (gateway) returns a result but Phase C rolls back, no financial data is lost — the gateway has the source of truth.

**Tests added:** `PaymentIntentV2ServiceTest` + `PaymentIntentV2ServiceMutationTest` — added `@Mock PlatformTransactionManager transactionManager`. `TransactionTemplate` with a mocked TM executes callbacks synchronously; existing test logic required no structural changes. Cumulative: 138 tests.

**Residual risks:** `PaymentOutcomeReconciler` must be audited to confirm it correctly identifies PROCESSING intents and re-applies Phase C without creating duplicate attempts. Reconciliation correctness is a P1-4/P1-5 concern.

---

### 2.5 ProjectionRebuildService Pagination Hardening

**Original risk:** All 9 rebuild methods in `ProjectionRebuildService` were annotated `@Transactional` and called `findAll()` without pagination. Rebuilding any projection loaded the entire corresponding source table into heap within a single long-running transaction, holding a JDBC connection and potentially OOMing on large tables.

**Root cause:** The initial implementation used a simple "delete all, reload all" pattern that works in development with small datasets but is unsafe in production.

**Implementation approach:**
- Removed `@Transactional` from all 9 rebuild methods. Each method now uses a `do-while` loop with `PageRequest.of(page, 500, Sort.by("id"))`, fetching 500 rows per page until the page is empty.
- `deleteAllInBatch()` runs in its own short transaction (from `SimpleJpaRepository`).
- Each upsert call runs in its own transaction from downstream `@Transactional` service methods.
- Constant `REBUILD_PAGE_SIZE = 500` defined on the class.

**Transaction implications:** No single transaction spans more than 500 rows of source data. Connection hold time is bounded. Individual page failures do not roll back previous pages — rebuilds are not atomic, which is acceptable because projections are derived/reconstructable state, not authoritative financial data.

**Concurrency implications:** If an event is applied to a projection while a rebuild is in progress, the event-driven write may be overwritten or may apply on top of stale rebuild data. Rebuild should be treated as an admin operation performed on quiesced or isolated instances. No locking currently prevents concurrent rebuild + event application.

**Rollback implications:** If a rebuild fails mid-way (e.g., page 47 of 100), the projection is partially rebuilt. The admin must re-run the rebuild from scratch. No compensating mechanism exists.

**Tests added:** `ProjectionRebuildServiceTest` — added 12 missing `@Mock` fields; updated 4 stubs from `findAll()` → `findAll(any(Pageable.class))`; added 14 new tests (2 per previously uncovered rebuild method); `singlePage()` helper wraps test data in `PageImpl<T>`. Also fixed `Phase19ProjectionHardeningTests` two stale `findAll()` stubs. Cumulative: 157 tests (after subsequent fixes: 196 including all later steps).

**Residual risks:** `DisputeReserveCompletenessChecker.check()` (integrity checker) still calls `disputeRepository.findAll()` without pagination — documented in Section 4.

---

### 2.6 API Key Authentication Wiring (`ApiKeyAuthenticationFilter`)

**Original risk:** `ApiKeyAuthenticator` existed as a bean but was never registered in the Spring Security filter chain. All merchant API endpoints were effectively unauthenticated via API key — only JWT-based auth was active.

**Root cause:** The filter implementation was incomplete; `SecurityConfig` was never updated to register the filter.

**Implementation approach:**
- Created `ApiKeyAuthenticationToken extends AbstractAuthenticationToken`:
  - Principal: `MerchantApiKey` entity
  - `getCredentials()` returns `null` — raw key is never exposed after authentication
  - Constructed `authenticated=true`
- Created `ApiKeyAuthenticationFilter extends OncePerRequestFilter`:
  - Accepts `Authorization: ApiKey <raw-key>` (preferred) or `X-Api-Key: <raw-key>` (alternative) — consistent with `RateLimitInterceptor`
  - Skips if `SecurityContextHolder` already populated (JWT took precedence)
  - Delegates to `ApiKeyAuthenticator.authenticate(rawKey)` returning `Optional<MerchantApiKey>`
  - Parses `scopesJson` (JSON array) into `List<GrantedAuthority>` via `ObjectMapper`; on parse failure logs warning and grants no authorities (fail-soft on scopes)
  - Fails closed: unrecognised/revoked key → no auth set; authenticator exception → context cleared + chain continues
- `SecurityConfig`: added `ApiKeyAuthenticationFilter apiKeyAuthenticationFilter` field; registered with `.addFilterAfter(apiKeyFilter, JwtAuthenticationFilter.class)`

**Transaction implications:** None. The filter is stateless; `ApiKeyAuthenticator.authenticate()` may trigger a DB lookup (transaction is managed within `ApiKeyAuthenticator`).

**Concurrency implications:** `SecurityContextHolder` is thread-local. The filter sets auth and immediately passes to the chain — no shared mutable state.

**Rollback implications:** None applicable to a servlet filter.

**Tests added:** `ApiKeyAuthenticationFilterTest` — 13 tests across 4 nested classes: `HeaderExtraction` (5 tests), `AuthOutcomes` (4 tests), `AlreadyAuthenticated` (1 test), `TokenBehaviour` (3 tests). Cumulative: 170 tests.

**Residual risks:** Scope authorities are parsed and set on the token, but no `@PreAuthorize` annotation on any controller endpoint currently enforces specific scope requirements. The filter infrastructure is wired; enforcement is not yet active. This is the P1-4 scope enforcement gap (Section 4).

---

## 3. Phase 1 Work Completed

### 3.1 P1-1: RenewalService Transactional Redesign

#### Problem statement

`RenewalService.processRenewal()` was annotated `@Transactional`. The body called `paymentGatewayPort.charge(pi.getId())` (line 110 of the original file) inside that transaction. This held a JDBC connection for the full gateway round-trip — a potentially multi-second external call — for every subscription renewal. Under load (many subscriptions renewing simultaneously), this exhausts the connection pool.

A second, more serious problem: if the gateway returned SUCCESS but the outer transaction subsequently rolled back (e.g., disk full, constraint violation in `onPaymentSucceeded`), the subscription period was not advanced and the invoice was not marked PAID, but the customer had been charged. The next renewal cycle would re-charge for the same period.

#### Invariant being protected

*A subscription must be charged at most once per renewal period. If a gateway charge succeeds, the subscription period advance and the invoice PAID mark must commit in the same durable transaction.*

#### Architecture: NOT_SUPPORTED + three-phase split

```
processRenewal(subscriptionId)
  @Transactional(NOT_SUPPORTED)
  │
  ├─ Phase A — TransactionTemplate (REQUIRED)
  │    ├─ findById(subscriptionId) → validates ACTIVE, !cancelAtPeriodEnd
  │    ├─ invoiceService.createInvoiceForSubscription() [joins Phase A tx]
  │    ├─ InvoicePeriodGuard.assertNoPeriodOverlap() [runs inside createInvoice]
  │    ├─ if totalAmount ≤ 0: onPaymentSucceeded + advanceSubscriptionPeriod → returns null
  │    ├─ if cancelAtPeriodEnd: cancelAtPeriodEnd(sub) → returns null
  │    ├─ paymentIntentService.createForInvoice() [joins Phase A tx]
  │    └─ returns PhaseAOutcome(invoiceId, piId, periodEnd) ← COMMIT
  │         Phase A tx committed here; sub is detached
  │
  ├─ Phase B — no transaction, no JDBC connection
  │    └─ paymentGatewayPort.charge(piId)
  │         on exception → caught, logs error, returns FAILED
  │
  └─ Phase C — TransactionTemplate (REQUIRES_NEW)
       ├─ if SUCCESS:
       │    ├─ invoiceService.onPaymentSucceeded(invoiceId) [joins Phase C tx]
       │    ├─ advanceSubscriptionPeriod(subscriptionId, periodEnd) [joins Phase C tx]
       │    ├─ findById(subscriptionId) → fresh managed entity for recordHistory
       │    └─ recordHistory(freshSub, RENEWED, ACTIVE, ...) [joins Phase C tx]
       └─ if FAILED:
            ├─ findById(subscriptionId) → fresh managed entity
            ├─ setStatus(PAST_DUE) + setGraceUntil(+7d)
            ├─ subscriptionRepository.save(freshSub)
            └─ scheduleDunning(subscriptionId, invoiceId, now)
                COMMIT Phase C tx
```

#### Why `NOT_SUPPORTED` was chosen

`NOT_SUPPORTED` propagation suspends any ambient transaction rather than joining it. `RenewalScheduler.runRenewals()` is `@Transactional`, which is required to hold the `pg_try_advisory_xact_lock` advisory lock for the duration of the scheduler run. Without `NOT_SUPPORTED` on `processRenewal`, the scheduler's transaction would be active during the gateway call.

The alternative — removing `@Transactional` from the scheduler — would lose the advisory lock because `pg_try_advisory_xact_lock` is released when its enclosing transaction ends. `SchedulerLockService.tryAcquireForBatch()` explicitly requires an active transaction.

`NOT_SUPPORTED` correctly suspends the scheduler's transaction (parking the connection) for the duration of each `processRenewal()` call, then resumes it after. The advisory lock remains held on the parked connection throughout. See advisory lock interaction in Section 3.1.7.

#### Why `REQUIRES_NEW` Phase C exists

Phase C must be independent from Phase A. If Phase A committed the invoice + PI but the JVM crashes before Phase C, the next scheduler cycle must be able to:
1. Find the existing OPEN invoice (Phase A committed it).
2. The `InvoicePeriodGuard` blocks a duplicate invoice for the same period.
3. The PI exists — the scheduler can detect the PROCESSING state.

A `REQUIRES_NEW` transaction for Phase C ensures Phase C's commit is independent of all other transactions. If Phase C fails (DB constraint, disk error), its rollback does not affect Phase A's committed data. The Phase C failure is caught at the caller level, logged as CRITICAL if the gateway outcome was SUCCESS, and re-thrown so the scheduler loop's catch block handles it.

#### Failure handling semantics

| Failure point | Outcome | Recovery |
|---|---|---|
| Phase A fails (any exception) | Rolled back, no invoice, no charge | Next scheduler cycle retries normally |
| Phase A commits, JVM crash | Invoice + PI committed, OPEN status | Next cycle blocked by `InvoicePeriodGuard`; period guard also blocks re-charge for same period |
| Phase B — gateway exception | Caught, treated as FAILED | Phase C runs the FAILED path; dunning scheduled |
| Phase B — gateway timeout (no response) | Caught, treated as FAILED | Same as exception; potential orphaned charge at gateway — requires reconciliation |
| Phase C fails after FAILED gateway | Rolled back | Next scheduler cycle: sub is still ACTIVE, invoice is still OPEN, `InvoicePeriodGuard` blocks duplicate invoice. Dunning is not scheduled — manual investigation needed |
| Phase C fails after SUCCESS gateway | CRITICAL log with `sub_id`, `invoice_id`, `pi_id` | `renewal.phase_c.failure` metric fires; customer charged but subscription not advanced — requires manual reconciliation |

#### Double-charge prevention reasoning

The `InvoicePeriodGuard` (`InvoicePeriodGuard.assertNoPeriodOverlap()`) runs inside `invoiceService.createInvoiceForSubscription()` in Phase A. It queries for any OPEN or PAID invoice covering the same `[periodStart, periodEnd)` for the subscription. Phase A commits this invoice row before the gateway is called.

If the JVM crashes between Phase A commit and Phase B (or between Phase B and Phase C), the next scheduler cycle finds:
- The subscription's `next_renewal_at` has already elapsed (not yet advanced — Phase C didn't run).
- When Phase A runs again, `createInvoiceForSubscription()` calls `InvoicePeriodGuard`, which finds the existing OPEN invoice for the same period and throws `MembershipException(OVERLAPPING_INVOICE_PERIOD)`.
- The scheduler loop catches this exception, logs it, and continues to the next subscription.
- No second charge is attempted.

This means the crashed renewal will not self-recover automatically — it requires an operator to either manually complete Phase C (mark invoice PAID, advance period) or void the invoice and re-trigger renewal. This is an acceptable trade-off for correctness over automation.

#### Invoice-period invariant

```
assertNoPeriodOverlap(subscriptionId, periodStart, periodEnd)
  → findOverlappingActiveInvoices(subscriptionId, periodStart, periodEnd)
  → if any OPEN or PAID invoice overlaps: throw MembershipException(OVERLAPPING_INVOICE_PERIOD, 409)
```

This guard fires in Phase A inside the same transaction that creates the invoice. It is a SELECT-based pre-condition check — if two concurrent renewal attempts race, only one invoice can be committed due to the unique constraint on `(subscription_id, period_start, period_end)` combined with this guard. The second attempt will either see the first's committed row (READ_COMMITTED) and throw 409, or it will hit the DB unique constraint on commit.

#### Scheduler interaction behavior

`RenewalScheduler.runRenewals()` is `@Transactional`. It holds a PostgreSQL advisory lock via `schedulerLockService.tryAcquireForBatch(SCHEDULER_NAME)`, which executes `SELECT pg_try_advisory_xact_lock(...)`. This lock is transaction-scoped — it is released when the `runRenewals()` transaction commits.

When `renewalService.processRenewal()` is called within `runRenewals()`:
1. Spring suspends the scheduler's transaction (parks connection #1 with the advisory lock).
2. Phase A runs with a new connection (connection #2), commits, and releases connection #2.
3. Phase B runs with no connection.
4. Phase C runs with a new connection (connection #3), commits, and releases connection #3.
5. Spring resumes the scheduler's transaction (unparks connection #1).
6. The advisory lock remains valid on connection #1 throughout steps 2–5.

**Implication:** Connection #1 is held in the pool for the entire duration of all `processRenewal()` calls, even though no SQL is being executed on it during phases A/B/C. On a large renewal batch with many subscriptions, this means one connection per scheduler run is effectively reserved for the duration of the entire batch. Under a small connection pool, this reduces available connections by 1 per concurrently-running scheduler (but only one scheduler runs at a time due to the advisory lock).

#### Residual risks after P1-1

1. `DunningService.processDueAttempts()` — `@Transactional` + gateway call inside. Same pattern as the original `RenewalService` bug.
2. `DunningServiceV2Impl.processSingleV2Attempt()` — called inside `@Transactional processDueV2Attempts()`; calls `paymentGatewayPort.chargeWithCode()` inside the outer transaction.
3. Phase C failure after SUCCESS gateway — requires manual reconciliation; no automated recovery path.

#### Observability additions

| Metric | Tags | Meaning |
|---|---|---|
| `renewal.skipped` | `reason=not_active\|cancel_at_period_end\|credit_covered` | Renewal skipped without gateway call |
| `renewal.gateway.outcome` | `outcome=success\|failed\|exception` | Gateway call result |
| `renewal.completed` | `outcome=success\|failed` | Phase C committed successfully |
| `renewal.phase_c.failure` | `sub_id=<id>` | Phase C failed — action required if gateway was SUCCESS |

All counters emitted via `io.micrometer.core.instrument.MeterRegistry` injected into `RenewalService`.

#### Rollback behavior by phase

- Phase A rollback: invoice and PI rows are rolled back; no external side effects; next cycle retries cleanly.
- Phase B: no transaction; no rollback. Gateway exception is caught and treated as FAILED.
- Phase C rollback: invoice remains OPEN; subscription remains at old period. For SUCCESS gateway: CRITICAL log + metric; manual intervention. For FAILED gateway: sub is still PAST_DUE (already set during Phase A via `sub.getStatus()` — no, PAST_DUE is set in Phase C FAILED path). Actually: if Phase C FAILED path rolls back, sub remains ACTIVE with OPEN invoice. Dunning is not scheduled. Next cycle: InvoicePeriodGuard blocks re-billing. Manual correction required.

---

## 4. Remaining Risks

### 4.1 DunningServiceV2 Transactional Gateway Issue

| Field | Value |
|---|---|
| **Severity** | CRITICAL |
| **Class** | `DunningServiceV2Impl` (`com.firstclub.dunning.service.impl`) |
| **Method** | `processDueV2Attempts()` → `processSingleV2Attempt()` |
| **Blast radius** | All PAST_DUE subscriptions using V2 dunning policy |

**Failure mode:** `processDueV2Attempts()` is `@Transactional`. For each due attempt, it calls `processSingleV2Attempt()` in-process (same thread, same tx unless proxy is involved — note: `processSingleV2Attempt` is private, so no proxy interception). Inside `processSingleV2Attempt()`, at line 213: `ChargeResult chargeResult = paymentGatewayPort.chargeWithCode(pi.getId())`. This executes with the outer `processDueV2Attempts` transaction still active — JDBC connection held during the gateway round-trip.

**Note on SKIP LOCKED:** The `findDueForProcessingWithSkipLocked` query is inside the outer transaction. The row locks (FOR UPDATE SKIP LOCKED) are held for the full duration of processing all attempts in the batch. This compounds the connection-hold problem.

**Operational consequence:** Under high dunning volume or a slow gateway, connection pool exhaustion. In the worst case, the gateway holds the connection open for 30+ seconds per attempt × batch size.

**Financial consequence:** If the outer transaction rolls back due to a connection pool timeout, all attempt status updates in the batch are lost. Attempts remain SCHEDULED and will be re-processed next cycle — this can cause double-charges if the gateway accepted some charges that weren't acknowledged.

**Recommended mitigation:** Apply the same NOT_SUPPORTED + Phase A/B/C pattern as `RenewalService`. Each attempt should run in its own three-phase sequence. The outer `processDueV2Attempts` transaction should only load the batch list and coordinate; attempt processing should be factored out with NOT_SUPPORTED.

---

### 4.2 DunningService V1 Transactional Gateway Issue

| Field | Value |
|---|---|
| **Severity** | CRITICAL |
| **Class** | `DunningService` (`com.firstclub.dunning.service`) |
| **Method** | `processDueAttempts()` → `processSingleAttempt()` (in-process) |
| **Blast radius** | All subscriptions on V1 (legacy) dunning path |

**Failure mode:** `processDueAttempts()` is `@Transactional`. For each due attempt it calls the private `processSingleAttempt(attempt)` in-process. Inside `processSingleAttempt()`: `ChargeOutcome outcome = paymentGatewayPort.charge(pi.getId())` — gateway call with the outer tx still active and JDBC connection held.

**Operational consequence:** Same as 4.1 — connection pool exhaustion under load.

**Financial consequence:** Same risk of double-charge if the outer transaction rolls back after a gateway SUCCESS.

**Recommended mitigation:** Same three-phase split as RenewalService. If V1 is being sunset in favor of V2, prioritise migrating remaining subscriptions to V2 and document V1 decommission timeline before implementing the fix.

---

### 4.3 API Scope Enforcement Gap

| Field | Value |
|---|---|
| **Severity** | HIGH |
| **Class** | `ApiKeyAuthenticationFilter`, all controllers |
| **Blast radius** | Any endpoint reachable via API key |

**Failure mode:** `ApiKeyAuthenticationFilter` correctly parses the `scopesJson` field of a `MerchantApiKey` into `List<GrantedAuthority>`. The authorities are set on the `ApiKeyAuthenticationToken`. However, no controller method has `@PreAuthorize("hasAuthority('payments:write')")` or similar. As a result, a merchant API key with scopes `["reports:read"]` can call `POST /api/v1/payments/intents` and succeed.

**Operational consequence:** Scope restrictions in the API key configuration have no runtime effect. A compromised read-only key has write access.

**Financial consequence:** A compromised scoped key could trigger unauthorized charges.

**Recommended mitigation (P1-4):** Add `@PreAuthorize` annotations on all merchant-facing controller endpoints. Enable `@EnableMethodSecurity(prePostEnabled = true)` (already present in `SecurityConfig`). Coordinate scope strings with `MerchantApiKeyStatus` and document the scope vocabulary.

---

### 4.4 Idempotency Anonymous Principal Bug

| Field | Value |
|---|---|
| **Severity** | HIGH |
| **Class** | `IdempotencyFilter` (`com.firstclub.platform.idempotency`) |
| **Method** | `doFilterInternal()` at line ~152 |

**Failure mode:** `IdempotencyFilter.doFilterInternal()` extracts the merchant identifier via:
```java
String merchantId = request.getUserPrincipal() != null
        ? request.getUserPrincipal().getName()
        : ANONYMOUS;  // = "anonymous"
```

`request.getUserPrincipal()` is a servlet-level method. For JWT-authenticated requests, `UsernamePasswordAuthenticationToken` (principal is a `UserDetails` implementing `Principal`) works correctly. For API-key-authenticated requests, the principal is a `MerchantApiKey` JPA entity — which does not implement `java.security.Principal`. Depending on how Spring Security 6.x wraps the `Authentication` in the servlet's security model, `getUserPrincipal()` may return `null` for API-key sessions.

If it returns `null`, the idempotency key is namespaced under `"anonymous"` — shared across all unauthenticated and misconfigured API-key requests. Merchant A's idempotency key `"order-42"` could collide with Merchant B's `"order-42"`, causing Merchant B to receive a replayed response from Merchant A's previous request.

**Financial consequence:** Cross-merchant data leakage; incorrect replayed responses to financial operations.

**Recommended mitigation (P1-5):** Make `ApiKeyAuthenticationToken` implement `java.security.Principal` (or ensure `MerchantApiKey` does), returning `merchantId.toString()` as the name. Alternatively, extract the merchant ID from the `SecurityContext` directly inside `IdempotencyFilter` rather than relying on `getUserPrincipal()`.

---

### 4.5 Integrity Checker Unbounded Scan (`DisputeReserveCompletenessChecker`)

| Field | Value |
|---|---|
| **Severity** | MEDIUM |
| **Class** | `DisputeReserveCompletenessChecker` (`com.firstclub.integrity.checkers`) |
| **Method** | `check()` at line 43 |

**Failure mode:** `disputeRepository.findAll()` loads every `Dispute` row into heap, then filters in-memory for `OPEN` and `UNDER_REVIEW` status. As disputes accumulate, this grows without bound.

**Operational consequence:** OOM on large dispute volumes; integrity check job cannot run.

**Recommended mitigation:** Add `findByStatusIn(List<DisputeStatus> statuses)` to `DisputeRepository` and call it directly with `[OPEN, UNDER_REVIEW]`.

---

### 4.6 Webhook Secret Fail-Fast Gap

| Field | Value |
|---|---|
| **Severity** | MEDIUM |
| **Class** | `WebhookSignatureService` (`com.firstclub.payments.service`) |

**Failure mode:** `@Value("${payments.webhook.secret}") private String secret` is a field injection. Spring fails injection at application context initialization time if the property is missing — so this does fail at startup. However, it fails with a generic `BeanCreationException` rather than a meaningful `IllegalStateException` at boot with an actionable error message. Contrast with `EncryptedStringConverter` which throws `IllegalStateException("PII_ENC_KEY env var must be set")` with an explicit message.

**Operational consequence:** In production, if `payments.webhook.secret` is absent, the app fails to start but with a potentially confusing stack trace that may not immediately surface as a missing secret.

**Recommended mitigation:** Add a `@PostConstruct` or `StartupValidationRunner` check for `payments.webhook.secret`, similar to the `PII_ENC_KEY` validation pattern.

---

### 4.7 Revenue Recognition Unbounded Scan

| Field | Value |
|---|---|
| **Severity** | MEDIUM |
| **Class** | `RevenueRecognitionPostingServiceImpl` (`com.firstclub.ledger.revenue.service.impl`) |
| **Method** | `postDueRecognitionsForDate(LocalDate date)` |

**Failure mode:** `scheduleRepository.findByRecognitionDateLessThanEqualAndStatus(date, PENDING)` returns an unbounded `List<RevenueRecognitionSchedule>`. If recognition is paused for several days and a large backlog accumulates, the first resumed run loads all PENDING schedules into heap.

**Operational consequence:** OOM on first run after a multi-day recognition pause.

**Financial consequence:** Revenue recognition scheduler crashes; deferred revenue liability accounts are not updated until the job is fixed and re-run.

**Recommended mitigation:** Paginate the query: fetch 500 schedules per iteration, commit each `postSingleRecognitionInRun` independently (already uses `REQUIRES_NEW`), continue until no PENDING schedules remain.

---

### 4.8 Scheduler Advisory Lock — Connection Hold During Renewal Batch

| Field | Value |
|---|---|
| **Severity** | LOW-MEDIUM |
| **Class** | `RenewalScheduler`, `RevenueRecognitionScheduler` |

**Failure mode:** Schedulers that use `@Transactional` + `schedulerLockService.tryAcquireForBatch()` hold a JDBC connection for the full duration of their batch. This connection holds the `pg_try_advisory_xact_lock`. For `RenewalScheduler`, each `processRenewal()` call suspends the outer transaction (correct), but the connection remains parked in the pool in a "transaction-suspended" state for the entire batch duration. For a large renewal batch (e.g., 10,000 subscriptions), the connection is parked for the entire multi-minute batch.

**Operational consequence:** Under a small connection pool (e.g., HikariCP default 10), one connection per scheduler reduces available connections by 1 for the entire batch duration.

**Recommended mitigation:** Investigate whether `SchedulerLockService` can support a session-level advisory lock (`pg_try_advisory_lock`) that does not require an open transaction, allowing the scheduler method to release the connection after the lock is acquired.

---

## 5. Architectural Invariants

### 5.1 Double-Entry Invariants

- Every `LedgerEntry` must have at least two `LedgerLine` rows (one DEBIT, one CREDIT).
- Sum of DEBIT lines must equal sum of CREDIT lines for the entry.
- `LedgerPostingPolicy.validateLines(lines)` enforces this before persisting the entry.
- Account codes must exist in the chart of accounts (`LedgerAccount` table) before posting.

### 5.2 Immutable Ledger Assumptions

- `ImmutableLedgerGuard.assertNewEntry(entry)` fires inside `LedgerService.postEntry()` before any write. It verifies no entry with the same reference key already exists.
- No UPDATE or DELETE on `ledger_entries` or `ledger_lines` tables is permitted by application code.
- Corrections are posted as reversal entries (new debit/credit pairs that cancel the error), not by modifying existing rows.
- `LedgerImmutabilityIT` (integration test) verifies that attempted mutations throw.

### 5.3 Idempotency Guarantees

- `IdempotencyFilter` namespaces all idempotency records by `(merchantId, idempotencyKey)`.
- Redis provides an in-flight marker (NX lock) to prevent concurrent duplicate execution.
- DB `idempotency_records` table is authoritative; Redis is a fast-path cache.
- A stored response is replayed verbatim including status code and body.
- A key reused for a different endpoint or body hash returns 422 (ENDPOINT_MISMATCH or BODY_MISMATCH), not a replay.
- **Known gap:** API-key-authenticated requests may be namespaced as "anonymous" — see Section 4.4.

### 5.4 Payment Attempt Uniqueness Assumptions

- One `PaymentAttempt` per `confirmPaymentIntent` call.
- Phase A in `PaymentIntentV2ServiceImpl.confirmPaymentIntent` advances the `PaymentIntentV2` to PROCESSING before committing. A second concurrent call finding the intent in PROCESSING fails fast without reaching the gateway.
- `DunningService` creates a new `PaymentIntent` per dunning attempt (does not reuse the original intent).

### 5.5 Invoice Period Overlap Protection

- `InvoicePeriodGuard.assertNoPeriodOverlap()` is called inside `invoiceService.createInvoiceForSubscription()`.
- Checks for any OPEN or PAID invoice overlapping `[periodStart, periodEnd)` for the subscription.
- Throws `MembershipException(OVERLAPPING_INVOICE_PERIOD, 409)` on conflict.
- This is the primary guard against double-billing on JVM crash between Phase A commit and Phase C commit.
- The `excludeInvoiceId` overload allows invoice rebuild operations to exclude the invoice being rebuilt.

### 5.6 Reconciliation Guarantees

- `PaymentOutcomeReconciler` detects `PaymentIntentV2` rows in PROCESSING state and attempts to re-apply the gateway outcome.
- Outbox events (`domain_events` table) are published within the same transaction as the state change (transactional outbox pattern). No event is lost if the event-publishing transaction commits.
- `InvariantEngine` runs all registered `InvariantChecker` beans; checkers run independently (one checker failure does not prevent others from running).

### 5.7 Distributed Lock Ownership Assumptions

- `DistributedLockService` uses Lua scripts for all three operations (acquire, extend, release). The release script checks ownership before deleting.
- `LockHandle.close()` is the only safe release path. Never call `redisTemplate.delete(lockKey)` directly.
- When Redis is unavailable, `tryAcquire` returns `FAILED_REDIS_UNAVAILABLE`. The caller is responsible for deciding whether to proceed without a lock (unsafe) or to abort.
- Fencing tokens (`LockHandle.getFenceToken()`) are monotonically increasing values from `FencingTokenService`. Storage-layer guards can use these to reject stale writes.

### 5.8 Retry Safety Assumptions

- Renewal retry is driven by the scheduler re-processing subscriptions with elapsed `next_renewal_at`. The `InvoicePeriodGuard` prevents a retry from creating a duplicate invoice.
- Dunning retry is driven by SCHEDULED attempt rows. Each retry creates a new `PaymentIntent`.
- Revenue recognition is PENDING-until-POSTED; failed schedules remain PENDING and are retried on the next daily run automatically.
- Refund processing is lock-protected at the Redis level; the refund status transition from PENDING → COMPLETED/FAILED is inside the lock. Duplicate refund requests check DB state before submitting to gateway.

### 5.9 Transaction Boundary Rules

1. No gateway/network call may execute inside an open Spring-managed transaction.
2. Any method that calls a gateway must be annotated `@Transactional(propagation = NOT_SUPPORTED)`.
3. Pre-gateway DB writes (Phase A) must commit before the gateway call.
4. Post-gateway DB writes (Phase C) must be in a `PROPAGATION_REQUIRES_NEW` transaction independent of any ambient transaction.
5. `@Transactional(readOnly = true)` for all query-only methods.
6. Schedulers that require advisory locks must use `@Transactional` (for `pg_try_advisory_xact_lock`).

### 5.10 Gateway Interaction Rules

- The gateway is called at most once per `PhaseAOutcome` (once per invoice+PI created).
- A gateway exception is caught and treated as `FAILED` — never propagated unhandled to a transaction boundary.
- A gateway `FAILED` result schedules dunning; it does NOT mark the invoice PAID.
- A gateway `SUCCESS` result must atomically (in Phase C): mark invoice PAID, advance subscription period, record history.
- If Phase C fails after gateway SUCCESS, a CRITICAL log and metric must fire. No silent data loss.

---

## 6. Transaction Boundary Catalog

### 6.1 Subscription Renewal Flow (`RenewalService.processRenewal`)

```
OUTER METHOD: @Transactional(NOT_SUPPORTED)
  Phase A: TransactionTemplate (REQUIRED)
    Opens tx, acquires connection
    → subscriptionRepository.findById()                    [reads]
    → invoiceService.createInvoiceForSubscription()        [writes invoice, invoice_lines]
      └── InvoicePeriodGuard.assertNoPeriodOverlap()       [reads overlapping invoices]
      └── creditCarryForward, discounts                    [reads/writes]
    → paymentIntentService.createForInvoice()              [writes payment_intents]
    Commits, releases connection
  
  Phase B: NO TX — gateway call
    paymentGatewayPort.charge(piId)                       [external call, 0–30s]
  
  Phase C: TransactionTemplate (REQUIRES_NEW)
    Opens NEW tx, acquires new connection
    SUCCESS path:
      → invoiceService.onPaymentSucceeded(invoiceId)       [writes invoice status=PAID]
      → advanceSubscriptionPeriod()                        [writes subscription dates]
      → historyRepository.save()                           [writes subscription_history]
    FAILED path:
      → subscriptionRepository.save(PAST_DUE)              [writes subscription status]
      → dunningAttemptRepository.saveAll()                 [writes dunning_attempts x4]
    Commits, releases connection
```

**Operations that must NEVER happen inside a transaction:** `paymentGatewayPort.charge()`, `paymentGatewayPort.chargeWithCode()`, `gatewayCallService.submitPayment()`, any HTTP client call to an external service.

**Isolation:** READ_COMMITTED (PostgreSQL default). Phase A and Phase C each get a fresh snapshot.

**Rollback semantics:** Phase A rollback → clean retry. Phase C rollback (after FAILED gateway) → sub remains ACTIVE, invoice remains OPEN, dunning not scheduled. Phase C rollback (after SUCCESS gateway) → CRITICAL condition.

**Retry semantics:** `InvoicePeriodGuard` prevents Phase A from re-creating the invoice if Phase A already committed before the crash. The scheduler will see the elapsed `next_renewal_at` and attempt `processRenewal` again — it will be blocked by the guard and logged as a conflict.

---

### 6.2 Payment Intent Confirmation Flow (`PaymentIntentV2ServiceImpl.confirmPaymentIntent`)

```
OUTER METHOD: @Transactional(NOT_SUPPORTED) (overrides class @Transactional)
  Phase A: TransactionTemplate (REQUIRED)
    → validateIntent (status must be REQUIRES_PAYMENT_METHOD)
    → risk decision service (RiskDecisionService.evaluate)
    → paymentAttemptService.createAttempt()
    → intent.setStatus(PROCESSING)
    → paymentIntentV2Repository.save()
    Commits → PhaseAResult(detached intent, detached attempt)
  
  Phase B: NO TX
    → gatewayCallService.submitPayment(attempt)            [external, records latency]
    → GatewayResult(status, gatewayRef, rawResponse)
  
  Phase C: TransactionTemplate (REQUIRES_NEW)
    → executePhaseC(intent, attempt, gatewayResult, latencyMs)
    → paymentOutcomeReconciler.apply()
    → paymentAttemptRepository.save(attempt with outcome)
    → paymentIntentV2Repository.save(intent with new status)
    → domain event publication
    Commits → PaymentIntentV2ResponseDTO
```

---

### 6.3 Dunning V1 Flow (`DunningService.processDueAttempts`) — UNFIXED

```
@Transactional  ← PROBLEM: entire method, including gateway, in one tx
  for each attempt:
    → dunningAttemptRepository.find()                      [reads]
    → subscriptionRepository.findById()                    [reads]
    → invoiceRepository.findById()                         [reads]
    → paymentIntentService.createForInvoice()              [writes]
    → paymentGatewayPort.charge(pi.getId())               ← GATEWAY INSIDE TX ❌
    → if SUCCESS: invoiceService.onPaymentSucceeded()
    → if FAILED: failAttempt(), checkAndSuspendIfExhausted()
```

---

### 6.4 Dunning V2 Flow (`DunningServiceV2Impl.processDueV2Attempts`) — UNFIXED

```
@Transactional  ← PROBLEM
  findDueForProcessingWithSkipLocked()  ← row locks held from here
  for each attempt:
    processSingleV2Attempt(attempt)      ← private call, same tx
      → paymentGatewayPort.chargeWithCode(pi.getId())     ← GATEWAY INSIDE TX ❌
```

---

### 6.5 Revenue Recognition Flow (`RevenueRecognitionPostingServiceImpl`)

```
runDailyRecognition()  [@Transactional] ← holds connection for advisory lock
  └── postDueRecognitionsForDate(date)  [no tx annotation, inherits outer]
        → findByRecognitionDateLessThanEqualAndStatus()   ← unbounded list load
        for each schedule:
          → self.postSingleRecognitionInRun()  [@Transactional(REQUIRES_NEW)]
              → ledgerService.postEntry()       [writes ledger_entries, ledger_lines]
              → scheduleRepository.save(POSTED)
```

**Gap:** The `scheduleRepository.findByRecognitionDateLessThanEqualAndStatus()` call is inside the outer `@Transactional` transaction. The outer tx holds a connection while iterating the unbounded list. Each `postSingleRecognitionInRun` opens and closes its own `REQUIRES_NEW` transaction (separate connection), but the outer connection remains open throughout.

---

## 7. Concurrency & Locking Analysis

### 7.1 Advisory Lock Usage

**Mechanism:** PostgreSQL `pg_try_advisory_xact_lock(hash)`. Session-scoped variant (`pg_try_advisory_lock`) is not used.

**Holders:** All scheduled batch jobs:
- `RenewalScheduler.runRenewals()` — key derived from `"subscription-renewal"`
- `DunningScheduler.processDueAttempts()` — separate key
- `DunningSchedulerV2.processDueV2Attempts()` — separate key  
- `RevenueRecognitionScheduler.runDailyRecognition()` — key derived from `"revenue-recognition"`

**Release:** When the enclosing Spring `@Transactional` commits. If the method throws and the transaction rolls back, the lock is released.

**Risk:** `RenewalScheduler` suspends its transaction (NOT_SUPPORTED on `processRenewal`) for each subscription. The parked connection retains the advisory lock. For large renewal batches, this connection is parked for the full batch duration, reducing pool availability by 1.

### 7.2 Redis Distributed Lock Semantics

**Implementation:** `DistributedLockService` uses three Lua scripts:
- Acquire: `SET key token NX PX ttl` — atomic NX (set-if-not-exists)
- Release: `if redis.call('get', key) == token then redis.call('del', key) end` — owner-validated
- Extend: same ownership check before `PEXPIRE`

**Owner token:** `ownerProvider.currentOwnerToken()` — a unique string per JVM instance + thread.

**Fence token:** `FencingTokenService.nextToken()` — monotonically increasing. Downstream storage layers can use this to reject stale writes from a GC-paused or network-partitioned lock holder that lost its lock due to TTL expiry.

**Redis unavailability:** Returns `FAILED_REDIS_UNAVAILABLE`. The refund service rejects the request in this case.

**Current users:** `RefundServiceV2Impl` (for refund idempotency). The `IdempotencyFilter` also uses `RedisIdempotencyStore` for in-flight markers and response caching.

### 7.3 Scheduler Concurrency Behavior

**Multi-pod:** `PrimaryOnlySchedulerGuard.canRunScheduler()` provides a first-pass primary-pod filter. `SchedulerLockService.tryAcquireForBatch()` provides the definitive concurrency guard via advisory lock.

**DunningV2 SKIP LOCKED:** `findDueForProcessingWithSkipLocked(now, batchSize=50)` uses `SELECT ... FOR UPDATE SKIP LOCKED`. Multiple pods can run `DunningSchedulerV2` concurrently; each pod claims a disjoint batch of 50 attempts. Rows being processed by one pod are skipped by others. **Note:** The row locks are held for the duration of the outer `@Transactional processDueV2Attempts()`, which includes all gateway calls. See Section 4.1.

### 7.4 Known Race-Condition Gaps

1. **Concurrent renewal + dunning for the same subscription:** If `RenewalService` and `DunningService` both target the same subscription simultaneously (e.g., a PAST_DUE subscription whose grace period expires at the same time as a retry attempt), both might attempt to create a payment intent. The `InvoicePeriodGuard` prevents duplicate invoices but does not prevent two concurrent PI creations for the same invoice.

2. **Projection rebuild + event application:** No lock prevents a `ProjectionUpdateService.applyEvent()` call from writing to a projection table at the same time a `ProjectionRebuildService` rebuild is running for that projection. A rebuild interleaved with events can produce an inconsistent projection snapshot.

3. **Idempotency anonymous collision:** As documented in Section 4.4 — API-key requests may share the "anonymous" idempotency namespace.

---

## 8. Testing Strategy

### 8.1 Unit Test Strategy

**Framework:** JUnit 5 + Mockito (strict stubs via `@ExtendWith(MockitoExtension.class)`).

**Pattern:**
- `@Mock` all injected dependencies; `@InjectMocks` creates the system under test.
- `TransactionTemplate` with a mocked `PlatformTransactionManager` executes callbacks synchronously (mock TM returns null status; callbacks ignore null; commit/rollback are void no-ops). This correctly validates three-phase transaction logic without a real DB.
- `@BeforeEach` lenient stubs for `MeterRegistry.counter(anyString(), any(String[].class))` → mocked `Counter`; `counter.increment()` is a void mock.
- Nested `@Nested` classes organize tests by scenario (success, failure, edge cases).

**Current unit test count:** 196 (after Phase 0 + P1-1).

**Key test files:**
- `EncryptedStringConverterTest` — fail-fast and cross-key isolation tests
- `RefundServiceV2Test` + `RefundServiceV2MutationTest` — lock ownership, happy path, failure path
- `LedgerServiceTest` — SUM queries, no findAll(), batch findAllById
- `PaymentIntentV2ServiceTest` + `PaymentIntentV2ServiceMutationTest` — three-phase verification
- `ProjectionRebuildServiceTest` — paginated findAll, per-method rebuild coverage
- `ApiKeyAuthenticationFilterTest` — header extraction, auth outcomes, already-authenticated, token behavior
- `RenewalServiceTest` — cancel-at-period-end, success, failure, gateway-exception-as-FAILED, Phase-C-failure-propagation

### 8.2 Integration Test Strategy

**Framework:** Testcontainers + `PostgresIntegrationTestBase`.

**Requirement:** Docker daemon must be running. Tests that extend `PostgresIntegrationTestBase` will fail with `NoClassDefFoundError` when Docker is unavailable. These tests are excluded from CI environments without Docker.

**Known integration test files:**
- `BillingIntegrationTest` — invoice creation with real DB
- `DunningIntegrationTest` — dunning attempt processing
- `LedgerIntegrationTest`, `LedgerImmutabilityIT` — double-entry integrity
- `OutboxPollerIntegrationTest`, `OutboxDLQIntegrationTest` — outbox event processing
- `SubscriptionV2ControllerTest`, `SubscriptionScheduleControllerTest` — API-level tests

### 8.3 Concurrency Testing Strategy

**Testcontainers-based concurrency ITs** (require Docker):
- `DunningConcurrencyIT` — concurrent dunning attempt processing
- `PaymentConcurrencyIT` — concurrent payment intent confirmation
- `RefundConcurrencyIT` — concurrent refund requests (lock contention)
- `SubscriptionConcurrencyIT` — concurrent subscription state changes
- `ReconConcurrencyIT` — concurrent reconciliation

These tests verify that the locking and idempotency mechanisms correctly serialize concurrent operations. They must be run against PostgreSQL (not H2) because the concurrency behavior (SKIP LOCKED, advisory locks) is PostgreSQL-specific.

### 8.4 Rollback-Path Testing

Implemented via `doThrow()` patterns in unit tests:
- Phase C failure after gateway SUCCESS: `doThrow(new RuntimeException("Phase C DB failure")).when(invoiceService).onPaymentSucceeded(50L)` — verifies exception propagates.
- Gateway exception → FAILED path: `when(paymentGatewayPort.charge(100L)).thenThrow(...)` — verifies PAST_DUE + dunning scheduled.

### 8.5 Failure-Path and Chaos Testing

- `InvariantEngineTest` — verifies one checker failure does not block other checkers.
- `SystemIntegrityCheckerTests`, `LedgerIntegrityCheckerTests`, `PaymentIntegrityCheckerTests` — verify checker logic on injected violations.

### 8.6 Load-Sensitive Paths

The following paths are not currently covered by load tests and should be considered before production deployment:
- `RenewalScheduler.runRenewals()` — connection pool behavior under 10,000 concurrent renewals.
- `DunningServiceV2Impl.processDueV2Attempts()` — SKIP LOCKED behavior under concurrent pods.
- `RevenueRecognitionPostingService.postDueRecognitionsForDate()` — unbounded load after backlog.

### 8.7 Docker/PostgreSQL Integration Requirements

All integration tests require:
1. Docker daemon running on the test host.
2. `PostgresIntegrationTestBase` pulls `postgres:15` via Testcontainers.
3. Schema migration via Flyway or Liquibase on test container startup.

Run integration tests separately from unit tests:
```
mvn test -Dexclude="**/*IT.java,**/*IntegrationTest.java"  # unit only
mvn verify -Dinclude="**/*IT.java,**/*IntegrationTest.java"  # integration only
```

---

## 9. Migration & Rollout Strategy

### 9.1 Safe Deployment Ordering

All Phase 0 and Phase 1 changes are backward-compatible with the existing database schema. No schema migrations are required for any completed fix. The deployment order within a rolling deploy:

1. Deploy new `EncryptedStringConverter` (Step 1) with `PII_ENC_KEY` set in all pods simultaneously. Pods without the env var will refuse to start — do not proceed if the env var is not available in the target environment.
2. All other Phase 0 changes (Steps 2–6) and Phase 1-1 are code-only. Rolling deploy safe.

### 9.2 Backward Compatibility Constraints

- **Redis key namespace change (refund lock):** `refund:lock:{id}` → `lock:refund:{id}`. During rolling deploy, an old-format lock may coexist with a new pod. Because the lock TTL is short (set during `tryAcquire`) and the `DistributedLockService` uses owner tokens, a new pod cannot accidentally release an old pod's lock. Risk window is one lock TTL duration. Acceptable.
- **ApiKey filter registration:** `SecurityConfig` now registers `ApiKeyAuthenticationFilter`. Old pods (pre-deploy) will authenticate API-key requests as unauthenticated; new pods will authenticate them. During rolling deploy, API-key requests may hit either pod type. This is a correctness improvement, not a regression.

### 9.3 Rollback-Safe Sequencing

All changes can be rolled back independently. The only stateful change with potential rollback consequences is Step 1 (PII key). If `EncryptedStringConverter` is rolled back to the version with the fallback key, the encrypted data written with `PII_ENC_KEY` will be unreadable by the fallback key — a data corruption scenario. **Do not roll back Step 1 after PII data has been written with the new key.**

### 9.4 Operational Monitoring Requirements

Before deploying P1-2 and beyond, ensure the following metrics are observable in Grafana/Prometheus:

- `renewal.gateway.outcome{outcome="exception"}` — alert if non-zero
- `renewal.phase_c.failure` — alert always (should be 0)
- `renewal.completed{outcome="success"}` — track daily renewal success rate
- HikariCP connection pool saturation — alert if pool utilization exceeds 80% during scheduler windows
- `dunning.gateway.outcome` (to be added in P1-2/P1-3) — after dunning fixes

### 9.5 Production Rollout Guardrails

1. Run full unit test suite (`mvn test -Dexclude=...`) in CI before merge.
2. Run integration tests against a staging PostgreSQL instance before production.
3. Verify `PII_ENC_KEY` is set in the production environment before deploying Step 1.
4. Monitor `renewal.phase_c.failure` metric for 24 hours after P1-1 deploy.
5. Review HikariCP pool metrics during the first scheduler run after P1-1 deploy.

---

## 10. Next Recommended Execution Order

### P1-2: Fix DunningService V1 Gateway-in-Transaction

**Target:** `DunningService.processDueAttempts()` and `processSingleAttempt(DunningAttempt attempt)`

**Approach:** Apply the same NOT_SUPPORTED + Phase A/B/C pattern. The outer `processDueAttempts()` becomes `@Transactional(NOT_SUPPORTED)`. Load the due-attempt list in a `TransactionTemplate` (REQUIRED). For each attempt:
- Phase A (TransactionTemplate REQUIRED): load subscription, invoice, create PI, validate state guards — commit.
- Phase B (no tx): `paymentGatewayPort.charge(piId)`.
- Phase C (TransactionTemplate REQUIRES_NEW): persist outcome.

**Rationale:** V1 dunning is a simpler service than V2; less logic means lower implementation risk. Fixing V1 first establishes the pattern before tackling V2's SKIP LOCKED complexity.

**Estimated blast radius:** All subscriptions on V1 dunning. Test `DunningServiceTest` + `DunningConcurrencyIT`.

**Testing requirements before merge:**
- `DunningServiceTest`: existing tests must pass; add gateway-throws-as-FAILED and Phase-C-failure tests.
- `DunningConcurrencyIT`: run against PostgreSQL.

---

### P1-3: Fix DunningServiceV2 Gateway-in-Transaction

**Target:** `DunningServiceV2Impl.processDueV2Attempts()` and `processSingleV2Attempt()`

**Complexity:** Higher than P1-2 because:
- `processDueV2Attempts()` uses SKIP LOCKED row-level locks in its outer transaction. The row locks must remain held only for the duration needed — not across gateway calls.
- `processSingleV2Attempt()` is private (no Spring proxy), so `@Transactional(REQUIRES_NEW)` self-invocation won't work. The Phase A/B/C template must be called through an extracted method or through self-injection (already used for `postSingleRecognitionInRun` in `RevenueRecognitionPostingServiceImpl`).
- The SKIP LOCKED batch load should move into its own short transaction that releases row locks after extracting the IDs, then each attempt processes independently.

**Approach:** 
- `processDueV2Attempts()`: `@Transactional(NOT_SUPPORTED)` (suspends nothing, just clears context). Load attempt IDs in a `TransactionTemplate` with FOR UPDATE SKIP LOCKED (50 batch), commit immediately to release row locks. For each attempt ID, call `processSingleV2AttemptWithPhases(attemptId)` with NOT_SUPPORTED + Phase A/B/C.

**Estimated blast radius:** All PAST_DUE subscriptions on V2 dunning policy. Test `DunningServiceV2Test` + `DunningServiceV2MutationTest` + `DunningConcurrencyIT`.

---

### P1-4: API Scope Enforcement

**Target:** All merchant-facing controller endpoints; `SecurityConfig`; scope vocabulary documentation.

**Approach:**
- Define scope constants (e.g., `"payments:write"`, `"payments:read"`, `"subscriptions:read"`, `"subscriptions:write"`, `"refunds:write"`).
- Add `@PreAuthorize("hasAuthority('payments:write')")` to all mutating payment endpoints.
- Ensure `@EnableMethodSecurity(prePostEnabled = true)` is active in `SecurityConfig` (already present).
- Test with `ApiKeyAuthenticationToken` carrying specific authority lists and verify 403 on insufficient scope.

**Estimated blast radius:** Any API-key–based integration that does not include correct scopes will begin receiving 403 responses after this change. Coordinate with merchants before enabling.

---

### P1-5: Fix Idempotency Anonymous Principal Bug

**Target:** `IdempotencyFilter` + `ApiKeyAuthenticationToken` or `MerchantApiKey`

**Approach (Option A — preferred):** Make `ApiKeyAuthenticationToken.getName()` return `"merchant:" + apiKey.getMerchantId()`. Ensure `Authentication.getName()` correctly exposes this through Spring Security's `SecurityContextHolderFilter` so `request.getUserPrincipal().getName()` returns the merchant ID string.

**Approach (Option B — fallback):** Extract the merchant ID from `SecurityContext.getAuthentication()` directly inside `IdempotencyFilter` rather than relying on `getUserPrincipal()`. If the auth is `ApiKeyAuthenticationToken`, cast and call `((MerchantApiKey) auth.getPrincipal()).getMerchantId()`.

**Estimated blast radius:** Existing idempotency records keyed under "anonymous" will not be migrated — any in-flight requests that were API-key-authenticated will lose their "in-flight" markers upon deploy. Coordinate rollout during a low-traffic window.

**Testing requirements:** Add `IdempotencyFilterTest` cases for API-key-authenticated requests verifying the merchant ID is used as the namespace.

---

### Rationale for ordering

| Step | Reason ordered here |
|---|---|
| P1-2 | Simpler V1 service; establishes pattern for P1-3; higher financial risk than scope enforcement |
| P1-3 | Depends on P1-2 pattern validation; SKIP LOCKED complexity means it should not be first |
| P1-4 | No financial risk if delayed — scope is informational only until enforced; safer to defer until after financial fixes |
| P1-5 | Idempotency bug is live but requires coordination (migration window); financial risk is lower than gateway-in-tx bugs |
