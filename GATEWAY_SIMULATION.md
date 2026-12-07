# Payments and Ledger Engine — Gateway Simulation Guide

> **Last updated:** 2026-05-22  
> **Purpose:** The simulated gateway mimics real fintech gateway behaviour without integrating live payment credentials, PCI scope, or paid infrastructure.

---

## Overview

The payment platform ships with a production-grade gateway simulator that:

- Models realistic outcome distributions (85% success, 10% decline, 5% timeout)
- Implements bimodal latency (fast path ~200ms, slow path ~1500ms)
- Returns realistic decline codes that map to the dunning engine's failure categories
- Supports UNKNOWN outcomes requiring async reconciliation
- Is deterministically seedable for reproducible test scenarios
- Emits `gateway.simulation.*` Prometheus metrics for observability

---

## Architecture

```
PaymentGatewayCallService.submitPayment()
  │
  ├── FailureInjectionService.shouldInject() ← chaos override (sandbox only)
  │
  └── RealisticGatewaySimulator.simulate()
        │
        ├── ALWAYS_SUCCEED  → GatewayResult.succeeded(txnId, "00", latencyMs)
        ├── ALWAYS_FAIL     → GatewayResult.failed(CARD_DECLINED, ...)
        ├── ALWAYS_TIMEOUT  → GatewayResult.timeout(timeoutMs)
        ├── ALWAYS_UNKNOWN  → GatewayResult.unknown(partialTxnId, ...)
        └── REALISTIC       → probabilistic distribution (configurable)
```

---

## Configuration

### `app.gateway.simulation.*` properties

| Property | Default | Description |
|----------|---------|-------------|
| `mode` | `REALISTIC` | Simulation mode: `REALISTIC`, `ALWAYS_SUCCEED`, `ALWAYS_FAIL`, `ALWAYS_TIMEOUT`, `ALWAYS_UNKNOWN` |
| `success-rate-pct` | `85` | % of calls resulting in SUCCEEDED |
| `failure-rate-pct` | `10` | % of calls resulting in hard FAILED |
| `timeout-rate-pct` | `5` | % of calls resulting in TIMEOUT (→ UNKNOWN) |
| `unknown-rate-pct` | `3` | % of calls resulting in explicit UNKNOWN |
| `min-latency-ms` | `80` | Minimum simulated latency |
| `max-latency-ms` | `2200` | Maximum simulated latency |
| `fast-path-pct` | `75` | % of calls on fast path (~200ms vs ~1500ms) |
| `deterministic-seed` | `0` | Seed for reproducible tests (0 = random) |

---

## Simulation Modes

### `REALISTIC` — Production-fidelity distribution

The default mode. Each call rolls a random outcome based on the configured rates:

```
Roll 0–84:  → SUCCEEDED  (txnId: GATEWAY-XXXXXXXXXXXX, code: "00")
Roll 85–94: → FAILED     (decline code from pool: card_declined, insufficient_funds, ...)
Roll 95–99: → TIMEOUT    (outcome becomes UNKNOWN, async reconciliation required)
Roll 100+:  → UNKNOWN    (partial txnId: ASYNC-GATEWAY-XXXXXXXXXXXX)
```

Latency distribution is bimodal:
- 75% of calls: `minLatencyMs` to `min(300, maxLatencyMs)` (fast path, ~200ms)
- 25% of calls: `max(800, minLatencyMs)` to `maxLatencyMs` (slow path, ~1500ms)

### `ALWAYS_SUCCEED`

All calls return `SUCCEEDED`. Used for:
- Integration testing happy paths
- Load testing without concern for failure handling

### `ALWAYS_FAIL`

All calls return `FAILED` with `CARD_DECLINED`. Used for:
- Testing dunning retry logic
- Verifying circuit breaker threshold calculations

### `ALWAYS_TIMEOUT`

All calls return `TIMEOUT`. Used for:
- Testing UNKNOWN outcome handling
- Verifying async reconciliation pipeline
- Circuit breaker timeout classification

### `ALWAYS_UNKNOWN`

All calls return `UNKNOWN` with a partial transaction ID. Used for:
- Testing that reconciliation correctly handles gateway async settlement
- Verifying that partial txnIds are stored for later lookup

---

## Decline Code Pool

When `mode=ALWAYS_FAIL` or a failure roll occurs in `REALISTIC` mode, a decline code is selected from a weighted pool:

| Code | Frequency | Failure Category | Retriable |
|------|-----------|-----------------|-----------|
| `card_declined` | 30% | ISSUER_DECLINE | No |
| `insufficient_funds` | 15% | ISSUER_DECLINE | No |
| `do_not_honor` | 15% | ISSUER_DECLINE | No |
| `expired_card` | 10% | ISSUER_DECLINE | No |
| `processing_error` | 10% | GATEWAY_ERROR | Yes |
| `issuer_unavailable` | 10% | NETWORK | Yes |
| `restricted_card` | 5% | ISSUER_DECLINE | No |
| `stolen_card` | 3% | RISK_BLOCK | No |
| `duplicate_transaction` | 2% | GATEWAY_ERROR | No |

---

## Deterministic Seeds

For reproducible test scenarios, set `app.gateway.simulation.deterministic-seed` to any non-zero long.

Each `(intentId, attemptNumber)` pair always produces the same outcome within a seed:

```java
// In test
@TestPropertySource(properties = {
    "app.gateway.simulation.mode=REALISTIC",
    "app.gateway.simulation.deterministic-seed=99999"
})
class MyIntegrationTest { ... }
```

Seed 42 with the default distribution produces approximately:
- 85 SUCCEEDED / 10 FAILED / 5 TIMEOUT per 100 calls (exact depends on seeded RNG)

---

## Metrics

| Metric | Labels | Description |
|--------|--------|-------------|
| `gateway.simulation.outcomes.total` | `outcome` | Cumulative outcome count |
| `gateway.simulation.latency.seconds` | — | P50/P95/P99 latency histogram |

```promql
# Outcome distribution over last 5 minutes
sum by (outcome) (rate(gateway_simulation_outcomes_total[5m]))

# P99 simulated latency
histogram_quantile(0.99, rate(gateway_simulation_latency_seconds_bucket[5m]))
```

---

## UNKNOWN Outcome Flow

When the simulator returns `GatewayResult.unknown(...)`:

```
1. PaymentIntentV2ServiceImpl marks attempt status = UNKNOWN
2. PaymentOutcomeReconciler.recoverAll() polls gateway (simulated: returns SUCCEEDED or FAILED)
3. persistReconcileOutcome() updates attempt + intent to terminal status
4. Metrics emitted:
   - payment.unknown.recovery.resolved.total{outcome=SUCCEEDED}
   - payment.unknown.recovery.batch.duration
```

---

## Extending the Simulator

To add a new decline scenario (e.g., 3DS required):

1. Add to `GatewayDeclineCode` enum:
```java
THREE_DS_REQUIRED("3ds_required", FailureCategory.ISSUER_DECLINE, false),
```

2. Add to `DECLINE_POOL` in `RealisticGatewaySimulator`:
```java
GatewayDeclineCode.THREE_DS_REQUIRED,
```

3. Add handling in the dunning engine's failure classifier if needed.

---

## Production Replacement

To replace the simulator with a real gateway adapter:

1. Implement `PaymentGatewayCallService` (or override `simulateGatewayCall()`)
2. Inject real credentials via environment variables (`GATEWAY_API_KEY`, etc.)
3. Set `app.gateway-emulator.enabled=false` (enforced by `EnvironmentSafetyValidator` in prod)
4. The `PerGatewayCircuitBreakerRegistry`, reconciliation scheduler, and dunning engine require zero changes — they work with any `GatewayResult`-returning implementation
