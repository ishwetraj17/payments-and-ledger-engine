# SLO / SLA Guide — Payments and Ledger Engine

## Definitions

- **SLI** (Service Level Indicator): the metric being measured
- **SLO** (Service Level Objective): the target value for an SLI
- **SLA** (Service Level Agreement): the contractual commitment to merchants (typically looser than SLO to give operational headroom)
- **Error Budget**: `(1 - SLO) × time window` — the allowable downtime/degradation before the SLO is breached

---

## Tier 1 SLOs — Payment Processing (P1 Incident if Breached)

### SLO-1: Payment API Availability
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| `1 - (5xx_rate / total_rate)` | 5-minute rolling window | 99.9% (43 min/month budget) | 99.5% |

**Prometheus query:**
```promql
1 - (
  rate(http_server_requests_seconds_count{status=~"5..",job="payments-ledger",uri=~"/api/v1/payments.*"}[5m])
  / rate(http_server_requests_seconds_count{job="payments-ledger",uri=~"/api/v1/payments.*"}[5m])
)
```

### SLO-2: Payment API P99 Latency
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| P99 request duration | 5-minute rolling window | < 2 s | < 5 s |

**Prometheus query:**
```promql
histogram_quantile(0.99,
  rate(http_server_requests_seconds_bucket{job="payments-ledger",uri=~"/api/v1/payments.*"}[5m])
)
```

---

## Tier 2 SLOs — Event Pipeline (P2 Incident if Breached for > 15 min)

### SLO-3: Outbox Event Delivery Latency
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| Age of oldest undelivered outbox event | Point-in-time | < 60 s (P99) | < 5 min |

**Prometheus query:**
```promql
outbox_stuck_age_seconds
```

Interpretation: Under normal load, the outbox poller dispatches events within 1–5 seconds. SLO breach = oldest undelivered event > 60 s for more than 3 consecutive measurements (5 minutes).

### SLO-4: DLQ Depth
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| Total entries in DLQ | Point-in-time | < 100 | < 500 |

Breaching the DLQ SLO does not affect live payments but indicates a delivery failure trend that will become an availability issue if not addressed.

### SLO-5: Ledger Reconciliation Accuracy
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| `1 - (discrepancies / total_accounts)` | Daily reconciliation run | 100% (zero discrepancies) | 99.99% |

A non-zero discrepancy count is always a P1 incident. The SLA of 99.99% accounts for legitimate timing windows between event application and reconciliation snapshot.

---

## Tier 3 SLOs — Infrastructure (P2 Incident if Breached Sustained)

### SLO-6: DB Replica Lag
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| Replica replay lag | Point-in-time | < 30 s | < 2 min |

### SLO-7: JVM Heap Usage
| SLI | Measurement | SLO | SLA |
|-----|-------------|-----|-----|
| Heap used / max | Point-in-time | < 80% sustained | N/A (internal) |

---

## Error Budget Policy

### Monthly Error Budget (30-day window)

| SLO | Budget (downtime/month) | Budget Burn Rate Alert |
|-----|------------------------|------------------------|
| SLO-1 (99.9% availability) | 43 min | Alert if 5% budget consumed in 1 h (burn rate > 36×) |
| SLO-2 (P99 < 2s) | 43 min above threshold | Alert if P99 > 2s for > 5 min |
| SLO-3 (outbox < 60s) | 43 min above threshold | Alert at `outbox_stuck_age_seconds > 60` for 3 min |

**Budget burn rate alert (Prometheus recording rule):**
```yaml
# Record 1-hour and 6-hour error rate windows for burn rate calculation
- record: job:http_5xx_rate:1h
  expr: rate(http_server_requests_seconds_count{status=~"5..",job="payments-ledger"}[1h])
         / rate(http_server_requests_seconds_count{job="payments-ledger"}[1h])

- alert: ErrorBudgetBurnRateCritical
  expr: job:http_5xx_rate:1h > 0.001 * 36   # 36× burn rate = 5% budget in 1h
  for: 2m
  labels:
    severity: critical
  annotations:
    summary: "Error budget burning at {{ $value | humanize }}× rate"
```

### When budget is exhausted
- Freeze all non-critical deployments
- Incident commander convenes reliability review
- Root cause must be documented in FAILURE_MODES.md before next deployment

---

## SLO Measurement Infrastructure

### Grafana SLO panels (in `payments-ledger-phase4-ops-dashboard.json`)
- Panel `API 5xx Error Rate`: thresholds at 1% (warning) and 5% (critical)
- Panel `API P99 Latency`: thresholds at 1s and 2s
- Panel `Outbox Backlog Age`: thresholds at 60s and 300s

### Prometheus recording rules (recommended addition to `alerting-rules.yml`)
```yaml
groups:
  - name: slo_recording_rules
    rules:
      - record: slo:http_availability:5m
        expr: >
          1 - (
            rate(http_server_requests_seconds_count{status=~"5..",job="payments-ledger"}[5m])
            / rate(http_server_requests_seconds_count{job="payments-ledger"}[5m])
          )

      - record: slo:payment_p99_latency:5m
        expr: >
          histogram_quantile(0.99,
            rate(http_server_requests_seconds_bucket{job="payments-ledger",uri=~"/api/v1/payments.*"}[5m])
          )
```

---

## Monthly SLO Review Checklist

- [ ] Export SLO dashboard snapshot for the month
- [ ] Calculate actual availability: `(total_requests - 5xx_requests) / total_requests × 100`
- [ ] Calculate P99 latency 99th percentile across all 5-min windows
- [ ] Document any SLO breaches with incident post-mortem references
- [ ] Review error budget remaining for each SLO
- [ ] Update SLO targets if consistently beating or missing thresholds
- [ ] Communicate SLO report to merchants if SLA commitment was at risk
