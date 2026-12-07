# Payments and Ledger Engine — Runbooks

> **Audience:** On-call engineers  
> **Last updated:** 2026-05-22

---

## Table of Contents

1. [Alert: PaymentConfirmErrorRateHigh](#1-paymentconfirmerrorratehigh)
2. [Alert: GatewayCircuitBreakerOpen](#2-gatewaycircuitbreakeropen)
3. [Alert: OutboxBacklogCriticallyOld](#3-outboxbacklogcriticallyold)
4. [Alert: WebhookSignatureFailureRateHigh](#4-webhooksignaturefailureratehigh)
5. [DLQ Handling](#5-dlq-handling)
6. [UNKNOWN Payment Reconciliation](#6-unknown-payment-reconciliation)
7. [Gateway Outage Handling](#7-gateway-outage-handling)
8. [Replay Attack Response](#8-replay-attack-response)
9. [Degraded Mode Operations](#9-degraded-mode-operations)
10. [Emergency Stop Procedures](#10-emergency-stop-procedures)

---

## 1. PaymentConfirmErrorRateHigh

**Severity:** Critical (P0)  
**Trigger:** >5% of `POST /payments/{id}/confirm` returning 5xx for 2+ minutes

### Diagnosis

```bash
# Check error rate in Prometheus
curl -s 'http://prometheus:9090/api/v1/query?query=rate(http_server_requests_seconds_count{uri=~".*/confirm",status=~"5.."}[5m])' | jq .

# Check application logs
journalctl -u payments-ledger --since "5 minutes ago" | grep "ERROR\|CRITICAL"

# Check DB pool saturation
curl -s http://app:8080/actuator/metrics/hikaricp.connections.active | jq .
```

### Root Causes and Fixes

| Root Cause | Signal | Fix |
|-----------|--------|-----|
| DB pool saturated | `hikaricp.connections.active` > 90% | Increase `app.datasource.api.max-pool-size` or find slow query |
| Gateway circuit breaker open | `dunning.gateway.cb.calls.total{to_state=OPEN}` > 0 | See [Gateway Outage](#7-gateway-outage-handling) |
| OOM / heap exhaustion | `jvm.memory.used` > 90% | Trigger heap dump, rolling restart |
| Risk engine blocking all traffic | `risk.decisions.total{action=BLOCK}` rate spike | Check risk rule config, escalate to risk team |

### Recovery Actions

```bash
# Rolling restart (does not lose in-flight payments — outbox ensures durability)
systemctl restart payments-ledger

# Force UNKNOWN payment reconciliation
curl -X POST http://app:8080/actuator/env -H 'Content-Type: application/json' \
  -d '{"name":"payments.recovery.force-run","value":"true"}'
```

---

## 2. GatewayCircuitBreakerOpen

**Severity:** Critical (P0)  
**Trigger:** Circuit breaker for any gateway transitions to OPEN state

### What Happened

The gateway's failure rate exceeded 50% over a 10-call sliding window. The circuit breaker opened to protect the system from cascading failures. New dunning charges through this gateway are blocked until the breaker recovers.

### Diagnosis

```bash
# Check which gateway's CB is open
curl -s 'http://prometheus:9090/api/v1/query?query=dunning_gateway_cb_calls_total{to_state="OPEN"}' | jq '.data.result[].metric'

# Check gateway failure rate
curl -s 'http://prometheus:9090/api/v1/query?query=rate(gateway_simulation_outcomes_total{outcome="FAILED"}[5m])' | jq .

# Check CB state via app logs
grep "CIRCUIT_BREAKER\|CB.*OPEN\|from_state.*OPEN" /var/log/payments-ledger/app.log | tail -20
```

### Recovery

**Automatic recovery:** After 30 seconds in OPEN state, the breaker enters HALF_OPEN and allows 3 probe calls. If all 3 succeed, it returns to CLOSED automatically.

**Manual intervention (if CB stays open):**

```bash
# Check if the gateway itself is healthy by querying status
# If gateway is healthy, clear CB state by restarting the dunning service
systemctl restart payments-ledger-dunning

# If gateway is down, activate degraded mode
curl -X POST http://app:8080/internal/chaos/activate/GATEWAY_FAILURE
```

### Escalation

If the CB stays open >15 minutes: escalate to the gateway provider (if real gateway) or check `app.gateway.simulation.mode` (if simulated).

---

## 3. OutboxBacklogCriticallyOld

**Severity:** Critical (P0)  
**Trigger:** Oldest unprocessed outbox event is >15 minutes old

### What Happened

The outbox poller has stopped processing, or is severely backed up. Domain events (payment status updates, webhook notifications, ledger credits) are not being delivered.

### Diagnosis

```bash
# Count pending outbox events
psql -c "SELECT status, COUNT(*) FROM outbox_events WHERE status IN ('NEW','PROCESSING') GROUP BY status;"

# Find stale PROCESSING events (lease expired)
psql -c "SELECT id, event_type, processing_owner, processing_started_at FROM outbox_events WHERE status='PROCESSING' AND lease_expires_at < NOW();"

# Check outbox scheduler logs
grep "OutboxPoller\|OUTBOX\|backlog" /var/log/payments-ledger/app.log | tail -30
```

### Recovery

```bash
# If poller thread is stuck, restart the application
systemctl restart payments-ledger

# If there are stale PROCESSING events with expired leases, force reset them
psql -c "UPDATE outbox_events SET status='NEW', processing_started_at=NULL, processing_owner=NULL, lease_expires_at=NULL WHERE status='PROCESSING' AND lease_expires_at < NOW();"

# Verify backlog is draining
watch -n 5 'psql -c "SELECT COUNT(*) FROM outbox_events WHERE status='"'"'NEW'"'"';"'
```

---

## 4. WebhookSignatureFailureRateHigh

**Severity:** Critical (security)  
**Trigger:** >10% of inbound webhooks have invalid HMAC signatures for 2+ minutes

### Possible Causes

| Cause | Likelihood | Action |
|-------|-----------|--------|
| Webhook secret rotated without updating provider | High | Verify `WEBHOOK_SECRET` env var matches provider config |
| Replay attack / credential theft | Medium | Rotate secret immediately, block source IPs |
| Clock skew causing freshness failures | Low | Check `webhook.validation.total{result=stale}` metric |
| Bug in new signature verification code | Low | Roll back last deployment |

### Secret Rotation

```bash
# Generate a new strong secret
NEW_SECRET=$(openssl rand -hex 32)

# Update the application (rolling restart safe — outbox durability preserves events)
export WEBHOOK_SECRET=$NEW_SECRET
systemctl restart payments-ledger

# Update the webhook secret in the payment gateway provider console
# (Stripe: Dashboard > Developers > Webhooks > Edit endpoint > Signing secret)
```

---

## 5. DLQ Handling

Dead-letter queue entries are outbox events that have exhausted all retry attempts.

### Investigation

```bash
# List DLQ entries
psql -c "SELECT id, event_type, aggregate_type, aggregate_id, last_error, attempts, created_at FROM outbox_events WHERE status='FAILED' ORDER BY created_at DESC LIMIT 20;"
```

### Remediation by failure category

| Category | Action |
|----------|--------|
| `PAYLOAD_PARSE_ERROR` | Fix the handler deserialization bug, then retry |
| `ACCOUNTING_ERROR` | Review ledger entries for consistency, manual correction required |
| `BUSINESS_RULE_VIOLATION` | Investigate the business invariant that was violated |
| `HANDLER_NOT_FOUND` | Register missing handler, then retry |
| `TRANSIENT_ERROR` | Safe to retry — gateway or DB was temporarily unavailable |

### Retry a DLQ entry

```bash
# Reset a specific event for retry
psql -c "UPDATE outbox_events SET status='NEW', attempts=0, next_attempt_at=NOW(), last_error=NULL WHERE id=<EVENT_ID>;"
```

---

## 6. UNKNOWN Payment Reconciliation

When a gateway call times out, the payment attempt enters `UNKNOWN` status. The reconciliation scheduler resolves these asynchronously.

### Check UNKNOWN payment volume

```bash
# Count current UNKNOWN attempts
psql -c "SELECT COUNT(*) FROM payment_attempts WHERE status='UNKNOWN';"

# Check reconciliation progress
curl -s 'http://prometheus:9090/api/v1/query?query=payment_unknown_recovery_resolved_total' | jq .

# Check for reconciliation errors
grep "RECONCILE\|UNKNOWN.*recovery\|PaymentOutcomeReconciler" /var/log/payments-ledger/app.log | grep "ERROR" | tail -10
```

### Force reconciliation run

```bash
# If the scheduler is behind, it will catch up automatically.
# If errors are accumulating, restart to clear any stuck threads:
systemctl restart payments-ledger
```

### Manual resolution (last resort)

```bash
# Verify gateway transaction status externally, then manually update
# CAUTION: Only do this after confirming with the gateway dashboard
psql -c "UPDATE payment_attempts SET status='SUCCEEDED', resolved_at=NOW() WHERE id=<ATTEMPT_ID>;"
psql -c "UPDATE payment_intents_v2 SET status='SUCCEEDED' WHERE id=<INTENT_ID>;"
```

---

## 7. Gateway Outage Handling

### Immediate response

1. **Verify** the gateway is down (check provider status page / health endpoint)
2. **Assess blast radius** — how many active dunning subscriptions route through this gateway?

```bash
# Check dunning attempts in-flight for the affected gateway
psql -c "SELECT COUNT(*) FROM dunning_attempts WHERE gateway_name='razorpay' AND status='PROCESSING';"
```

3. **Circuit breaker** will open automatically after failure threshold. No manual action needed for new attempts.

4. **In-flight UNKNOWN attempts** will be resolved by reconciliation once the gateway recovers.

### Extended outage (>30 minutes)

- Notify affected merchants if applicable
- Consider pausing dunning scheduler for the affected gateway segment
- Document all UNKNOWN/TIMEOUT attempts for post-recovery reconciliation

---

## 8. Replay Attack Response

**Signal:** `WebhookReplayAttackDetected` alert fires, or `webhook.validation.total{result=stale}` spikes.

### Immediate actions

1. Check source IPs of stale webhooks in access logs
2. Block attacking IPs at load balancer level
3. Verify no duplicate charges were created:

```bash
psql -c "SELECT payment_intent_id, COUNT(*) as charge_count FROM payment_attempts WHERE status='SUCCEEDED' GROUP BY payment_intent_id HAVING COUNT(*) > 1;"
```

4. If duplicate charges exist: escalate to payments team immediately (financial incident)

### Rotate webhook secret

See [Section 4](#4-webhooksignaturefailureratehigh) for rotation procedure.

---

## 9. Degraded Mode Operations

When a dependency is unavailable, the platform degrades gracefully:

| Dependency Down | Impact | Degraded Behaviour |
|----------------|--------|--------------------|
| Redis | Rate limiting, distributed locks | DB advisory locks used; rate limiting falls back to allow-list |
| Gateway | New payment charges fail | Circuit breaker opens; dunning paused for that gateway |
| Read replica | Read-heavy queries slower | All reads route to primary (pool pressure increases) |
| Outbox poller | Events queue up | Payments still accepted; events delivered when poller recovers |

---

## 10. Emergency Stop Procedures

### Stop all payment processing

```bash
# Disable gateway emulator / payment confirm endpoint via feature flag
psql -c "UPDATE feature_flags SET enabled=false WHERE flag_name='payments.confirm.enabled';"

# Or: block at nginx level
nginx -s reload  # after adding deny all to /payments/ location
```

### Stop dunning (prevent retrying failed payments)

```bash
# Pause the dunning scheduler by updating cron expression to distant future
# Set in application.properties and restart, or update DB feature flag
```

### Rollback procedure

```bash
# Identify previous stable version
git log --oneline -10

# Deploy previous version (zero-downtime via rolling restart)
./deploy.sh --version <PREVIOUS_TAG>

# Verify health
curl http://app:8080/actuator/health | jq .status
```
