# FirstClub Payment Platform — Chaos Testing Guide

> **Last updated:** 2026-05-22  
> **Profile requirement:** Chaos tests require `sandbox` or `dev` profile. They are structurally disabled in `prod` and `staging`.

---

## Overview

The chaos testing framework exercises eight failure scenarios against the payment platform and verifies that financial invariants are maintained throughout and after each fault injection.

### Invariants verified after every scenario

1. **No duplicate charges** — a single payment intent never has two SUCCEEDED attempts
2. **No ledger corruption** — debit/credit sums balance for every account
3. **Eventual reconciliation** — all UNKNOWN attempts reach a terminal state
4. **Outbox recovery** — all outbox events are processed (DONE or DLQ)
5. **Idempotency preservation** — repeated requests return identical responses

---

## Running Chaos Tests

### Via the failure injection API (manual)

```bash
# Start the application in sandbox profile
java -jar app.jar --spring.profiles.active=sandbox

# Activate gateway timeout injection (100%)
curl -X POST http://localhost:8080/internal/chaos/activate/GATEWAY_TIMEOUT

# Run payment flows against the system
# (use Postman, k6, or a test script)

# Check current injection state
curl http://localhost:8080/internal/chaos/status | jq .

# Reset all injections
curl -X POST http://localhost:8080/internal/chaos/reset
```

### Via properties (application-sandbox.properties)

```properties
app.failure-injection.enabled=true
app.failure-injection.gateway-timeout-rate-pct=20
app.failure-injection.gateway-failure-rate-pct=10
app.failure-injection.gateway-latency-ms=500
```

---

## Scenario Catalogue

### Scenario 1: Redis Unavailable

**Domain:** Redis  
**Injected fault:** Redis operations throw `ConnectionException` on every call  
**Expected behaviour:**
- Rate limiting falls back to allow-list (all requests permitted)
- Distributed locks fall back to DB advisory locks
- Idempotency checks fall back to DB `idempotency_keys` table
- No payment is lost or corrupted

**Verification:**
```bash
# Confirm payments still succeed
curl -X POST http://localhost:8080/api/v1/payments/{id}/confirm ...

# Check no idempotency violations
psql -c "SELECT payment_intent_id, COUNT(*) FROM payment_attempts WHERE status='SUCCEEDED' GROUP BY payment_intent_id HAVING COUNT(*)>1;"
```

---

### Scenario 2: Gateway 100% Timeout

**Domain:** Gateway  
**Injected fault:** All gateway calls return `TIMEOUT`  
**Expected behaviour:**
- All payment attempts transition to `UNKNOWN` status
- Reconciliation scheduler polls gateway and resolves each attempt
- Circuit breaker opens after threshold (5 failures / 10 calls)
- No permanent data loss

**Activation:**
```bash
curl -X POST http://localhost:8080/internal/chaos/activate/GATEWAY_TIMEOUT
```

**Verification:**
```sql
-- All should eventually reach SUCCEEDED or FAILED
SELECT status, COUNT(*) FROM payment_attempts GROUP BY status;
-- UNKNOWN count should drop to 0 within 2x reconciliation interval
```

---

### Scenario 3: Gateway 50% Hard Failure

**Domain:** Gateway  
**Injected fault:** ~50% of gateway calls return hard FAILED (decline codes)  
**Expected behaviour:**
- Circuit breaker opens after >50% failure rate over 10-call window
- Dunning engine stops routing new attempts through the tripped gateway
- HALF_OPEN probe calls recover the breaker when failure rate normalises
- All FAILED attempts record the correct decline code and failure category

**Activation:**
```properties
app.failure-injection.gateway-failure-rate-pct=50
```

**Key metric to watch:**
```promql
dunning_gateway_cb_calls_total{to_state="OPEN"}
dunning_gateway_cb_calls_total{to_state="CLOSED"}
```

---

### Scenario 4: Outbox Handler Exception

**Domain:** Outbox  
**Injected fault:** Outbox event handler throws `RuntimeException` on first invocation  
**Expected behaviour:**
- Outbox scheduler catches exception and increments `attempts` counter
- Event is rescheduled with exponential backoff
- After successful retry, event is marked `DONE`
- DLQ is only entered after max attempts are exhausted

**Verification:**
```sql
-- Confirm no events permanently stuck in PROCESSING
SELECT id, event_type, attempts, last_error FROM outbox_events WHERE status NOT IN ('DONE','FAILED');
-- Should be empty after poller catches up
```

---

### Scenario 5: Webhook Replay

**Domain:** Webhook  
**Injected fault:** Same webhook payload submitted twice with identical signature  
**Expected behaviour:**
- Second request is rejected with `409 Conflict` (idempotency dedup)
- Exactly one DONE entry in outbox for the event ID
- No duplicate ledger entries or payment status updates

**Test:**
```bash
PAYLOAD='{"type":"payment.succeeded","id":"evt_123","amount":999}'
SIGNATURE=$(curl -s -X POST http://localhost:8080/internal/test/sign-webhook -d "$PAYLOAD")

# First submission — accepted
curl -X POST http://localhost:8080/api/v1/webhooks/stripe \
  -H "Stripe-Signature: $SIGNATURE" -d "$PAYLOAD"
# Expected: 200 OK

# Second submission — deduplicated
curl -X POST http://localhost:8080/api/v1/webhooks/stripe \
  -H "Stripe-Signature: $SIGNATURE" -d "$PAYLOAD"
# Expected: 409 Conflict or 200 OK (idempotent response)
```

---

### Scenario 6: DB Pool Pressure

**Domain:** Database  
**Injected fault:** DB connection pool utilisation artificially inflated to 90%  
**Expected behaviour:**
- `app.pool.pressure.threshold-pct=80` guard fires
- Scheduler workloads are shed (non-critical batch jobs postponed)
- API pool remains responsive for payment confirm requests
- Metric `pool.pressure.active.pct` > 80% triggers warning log

**Activation:**
```properties
app.failure-injection.db-simulated-pool-pressure=true
```

---

### Scenario 7: Concurrent Dunning Race

**Domain:** Dunning  
**Injected fault:** Two concurrent threads process the same subscription simultaneously  
**Expected behaviour:**
- Advisory lock (`pg_try_advisory_xact_lock`) prevents double-charge
- Exactly one attempt transitions to `PROCESSING`; the other is rejected with lock failure
- No duplicate SUCCEEDED payment attempts for the same subscription billing cycle

**Verification (concurrent test):**
```java
// ConcurrentDunningRaceTest.java
@Test
void concurrentDunning_noDoubleCharge() {
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    
    Future<?> t1 = pool.submit(() -> { start.await(); dunningService.process(subId); });
    Future<?> t2 = pool.submit(() -> { start.await(); dunningService.process(subId); });
    start.countDown();
    
    t1.get(); t2.get();
    
    long succeededCount = paymentAttemptRepo.countBySubscriptionIdAndStatus(subId, SUCCEEDED);
    assertThat(succeededCount).isLessThanOrEqualTo(1);
}
```

---

### Scenario 8: Scheduler Starvation

**Domain:** Scheduler  
**Injected fault:** Outbox poller delayed by 3× its normal interval  
**Expected behaviour:**
- `outbox.backlog.age.seconds` breaches warn threshold (5 min) and critical threshold (15 min)
- Alert `OutboxBacklogCriticallyOld` fires
- When scheduler resumes, all queued events are processed in order (aggregate sequence preserved)
- No events lost; DONE count matches total created

---

## Expected vs Observed Behaviour Table

| Scenario | Expected | Observable Signal |
|----------|----------|-------------------|
| Redis Unavailable | Graceful degradation | No 5xx errors; `failure.injection.activations{scenario=redis_unavailable}` |
| Gateway 100% Timeout | All UNKNOWN → eventual resolution | `payment_unknown_recovery_resolved_total` increases |
| Gateway 50% Failure | CB opens, closes on recovery | `dunning_gateway_cb_calls_total{to_state=OPEN,CLOSED}` |
| Outbox Handler Exception | Retry + eventual DONE | `outbox_events.status` transitions |
| Webhook Replay | Idempotent response, single DONE | No duplicate ledger entries |
| DB Pool Pressure | Scheduler shed; API healthy | `hikaricp.connections.active` + `http_server_requests_seconds` |
| Concurrent Dunning Race | Single charge, lock rejection logged | `payment_attempts.status=SUCCEEDED count ≤ 1` |
| Scheduler Starvation | Alert fires, recovery without loss | `outbox_backlog_age_seconds` spike + drain |

---

## Chaos Metrics

```promql
# Active injections in the last minute
sum(increase(failure_injection_activations_total[1m])) by (scenario)

# Gateway simulation outcome during chaos
rate(gateway_simulation_outcomes_total[1m])

# Circuit breaker state transitions during chaos
rate(dunning_gateway_cb_calls_total[5m])
```
