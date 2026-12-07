# Payments and Ledger Engine — Observability Guide

> **Last updated:** 2026-05-22

---

## Architecture

```
App (Spring Boot)
  │
  ├── /actuator/prometheus  ←── Prometheus scrapes every 10s
  │         Metrics: JVM, HTTP, HikariCP, custom business metrics
  │
  ├── OTLP HTTP (port 4318)  ──→  Grafana Tempo
  │         Traces: payment.confirm, gateway.call, risk.evaluate, …
  │
  └── JSON logs (stdout)
            MDC fields: traceId, spanId, correlationId, merchantId, …
            Aggregated by: Loki / ELK / CloudWatch (prod)

Grafana
  ├── Datasource: Prometheus (metrics)
  ├── Datasource: Tempo (traces)
  └── Dashboards: payments-ledger-payments-dashboard.json
```

---

## Starting the Observability Stack

```bash
# Start full stack (app + Postgres + Tempo + Prometheus + Grafana)
docker-compose -f docker-compose.yml -f docker-compose.observability.yml up -d

# Access
open http://localhost:3000  # Grafana (admin/admin)
open http://localhost:9090  # Prometheus
```

---

## Key Metrics Reference

### Payment Gateway

| Metric | Labels | Meaning |
|--------|--------|---------|
| `gateway.simulation.outcomes.total` | `outcome={SUCCEEDED,FAILED,TIMEOUT,UNKNOWN}` | Outcome distribution |
| `gateway.simulation.latency.seconds` | — | Simulated call latency histogram |
| `dunning.gateway.cb.calls.total` | `gateway, from_state, to_state` | Circuit breaker state transitions |

### Payment Recovery (UNKNOWN outcomes)

| Metric | Labels | Meaning |
|--------|--------|---------|
| `payment.unknown.recovery.resolved.total` | `outcome={SUCCEEDED,FAILED,MANUAL_REVIEW}` | Per-outcome resolution count |
| `payment.unknown.recovery.attempt.error.total` | — | Reconciliation errors |
| `payment.unknown.recovery.batch.duration` | — | Reconciliation batch runtime |

### Outbox

| Metric | Labels | Meaning |
|--------|--------|---------|
| `outbox.backlog.age.seconds` | — | Age of oldest unprocessed event |
| `outbox.dispatch.rate` | `event_type` | Events processed per second |
| `outbox.retry.count` | `failure_category` | Retried event count by failure type |
| `outbox.dlq.entries.total` | — | DLQ entries (FAILED status) |

### Webhook Integrity

| Metric | Labels | Meaning |
|--------|--------|---------|
| `webhook.validation.total` | `result={ok,stale,invalid_sig,malformed}` | Validation outcome distribution |

### Risk Engine

| Metric | Labels | Meaning |
|--------|--------|---------|
| `risk.decisions.total` | `action={ALLOW,BLOCK,REVIEW,CHALLENGE}` | Risk decision distribution |

### Failure Injection (sandbox only)

| Metric | Labels | Meaning |
|--------|--------|---------|
| `failure.injection.activations` | `scenario, domain` | Chaos injection activation count |

---

## Distributed Tracing

### Span names

| Span | Triggered By |
|------|-------------|
| `payment.confirm` | `POST /payments/{id}/confirm` |
| `gateway.call` | `PaymentGatewayCallService.submitPayment()` |
| `risk.evaluate` | `RiskDecisionService.evaluate()` |
| `idempotency.check` | `IdempotencyFilter.doFilterInternal()` |
| `webhook.ingest` | `WebhookController.ingest()` |
| `dunning.phase_a` | `DunningServiceV2.executePhaseA()` |
| `dunning.phase_b` | `DunningServiceV2.executePhaseB()` |
| `dunning.phase_c` | `DunningReconciliationService.reconcile()` |
| `outbox.dispatch.{eventType}` | `OutboxPoller.processEvent()` |
| `recon.resolve` | `PaymentOutcomeReconciler.reconcileById()` |

### Trace attributes

| Attribute | Set By |
|-----------|--------|
| `payment.merchant_id` | Domain service |
| `payment.intent_id` | Domain service |
| `payment.attempt_id` | Domain service |
| `payment.gateway` | Gateway call service |
| `webhook.event_id` | Webhook ingest filter |
| `outbox.event_type` | Outbox poller |

### MDC fields in logs

Every log line emitted during an active HTTP request contains:

```json
{
  "traceId":       "0af7651916cd43dd8448eb211c80319c",
  "spanId":        "b7ad6b7169203331",
  "correlationId": "0af7651916cd43dd8448eb211c80319c",
  "requestId":     "req-uuid-here",
  "merchantId":    "42",
  "paymentIntentId": "1234"
}
```

`correlationId` is aligned with `traceId` when a W3C `traceparent` header is present on the incoming request.

### Finding traces

1. Open Grafana → Explore → Tempo datasource
2. Search by `service.name=payments-ledger` or by `payment.intent_id=<ID>`
3. Click any trace to see full span tree with attributes

---

## Dashboards

### Payment Health Dashboard (`payments-ledger-payments-dashboard.json`)

| Panel | Query |
|-------|-------|
| API Request Rate | `rate(http_server_requests_seconds_count{job="payments-ledger"}[1m])` |
| API P99 Latency | `histogram_quantile(0.99, rate(http_server_requests_seconds_bucket[5m])) * 1000` |
| Payment Confirm Error % | `rate(...{status=~"5.."}[1m]) / rate(...[1m]) * 100` |
| UNKNOWN Recovery Rate | `rate(payment.unknown.recovery.resolved.total[5m])` |
| Circuit Breaker State | `dunning_gateway_cb_calls_total{to_state="OPEN"}` |
| Outbox Backlog Age | `outbox_backlog_age_seconds` |

---

## Alert Rules

See `observability/alerts.yml` for all Prometheus alerting rules.

### Alert severity levels

| Level | Response Time | Examples |
|-------|--------------|---------|
| **Critical (P0)** | Immediate (page) | PaymentConfirmErrorRateHigh, GatewayCircuitBreakerOpen |
| **Warning (P1)** | Within 1 hour | GatewayTimeoutRateHigh, OutboxDLQGrowing |
| **Info** | Business hours | ChaosInjectionActive |

---

## SLO Targets

| SLO | Target | Measurement |
|-----|--------|-------------|
| Payment Confirm Success Rate | ≥ 99.9% | 1 - error rate (5xx) |
| Payment Confirm P99 Latency | ≤ 3000ms | `histogram_quantile(0.99, ...)` |
| Webhook Processing P99 Latency | ≤ 1000ms | `histogram_quantile(0.99, ...)` |
| Dunning Recovery Success Rate | ≥ 95% | `recovery.succeeded / recovery.total` |
| Outbox Max Backlog Age | ≤ 15 min | `outbox.backlog.age.seconds` |

---

## Useful Prometheus Queries

```promql
# Payment confirm success rate (30m window)
1 - (
  rate(http_server_requests_seconds_count{uri=~".*/confirm",status=~"5.."}[30m])
  / rate(http_server_requests_seconds_count{uri=~".*/confirm"}[30m])
)

# Gateway outcome distribution (pie)
sum by (outcome) (rate(gateway_simulation_outcomes_total[5m]))

# Circuit breaker opens in the last hour
increase(dunning_gateway_cb_calls_total{to_state="OPEN"}[1h])

# Top 5 slowest endpoints (P99)
topk(5, histogram_quantile(0.99, rate(http_server_requests_seconds_bucket{job="payments-ledger"}[5m])))

# UNKNOWN payment resolution rate
rate(payment_unknown_recovery_resolved_total[5m])
```
