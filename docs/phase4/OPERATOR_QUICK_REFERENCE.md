# Operator Quick Reference — Payments and Ledger Engine

**Keep this document bookmarked.** It covers the most common operational tasks in 1–3 steps.

---

## Health Checks

```bash
# Application health
curl -s http://localhost:8080/actuator/health | jq .

# Is the outbox moving?
curl -s http://localhost:8080/actuator/metrics/outbox.stuck.age.seconds | jq .measurements[0].value

# How many events in DLQ?
psql -c "SELECT COUNT(*) FROM dead_letter_queue WHERE status='PENDING';"

# Any stuck replay executions?
psql -c "SELECT id, execution_ref, started_at, last_cursor FROM replay_executions WHERE status='RUNNING';"

# Replica lag (seconds)
psql -h primary -c "SELECT replay_lag FROM pg_stat_replication;"
```

---

## Feature Flags

```bash
# List all flags
curl -s -H "Authorization: Bearer $ADMIN_TOKEN" http://localhost:8080/api/v2/admin/feature-flags

# Enable outbox poller
curl -s -X PUT -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"value":"true"}' \
  http://localhost:8080/api/v2/admin/feature-flags/OUTBOX_POLLER_ENABLED

# Switch delivery mode
curl -s -X PUT -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"value":"POLLING_ONLY"}' \
  http://localhost:8080/api/v2/admin/feature-flags/DUAL_DELIVERY_MODE
# Values: POLLING_ONLY | KAFKA_ONLY | DUAL
```

---

## Replay Operations

```bash
# Dry-run replay (always do this first)
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"fromEventId": 1000, "toEventId": 2000, "dryRun": true}' \
  http://localhost:8080/api/v2/admin/replay

# Start live replay
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"fromEventId": 1000, "toEventId": 2000, "dryRun": false}' \
  http://localhost:8080/api/v2/admin/replay

# Cancel a running replay
curl -s -X DELETE -H "Authorization: Bearer $ADMIN_TOKEN" \
  http://localhost:8080/api/v2/admin/replay/{executionRef}

# Check replay audit log
psql -c "SELECT outcome, COUNT(*) FROM replay_audit_log WHERE execution_id=42 GROUP BY outcome;"
```

---

## DLQ Operations

```bash
# View DLQ summary
psql -c "SELECT error_class, COUNT(*), MAX(created_at) FROM dead_letter_queue GROUP BY error_class ORDER BY COUNT(*) DESC;"

# Dry-run bulk replay
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"dryRun": true, "limit": 50}' \
  http://localhost:8080/api/v2/admin/dlq/bulk-replay

# Live bulk replay (after dry-run confirmed safe)
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"dryRun": false, "limit": 50}' \
  http://localhost:8080/api/v2/admin/dlq/bulk-replay

# Quarantine a poison entry
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"reason": "Poison message — schema incompatible"}' \
  http://localhost:8080/api/v2/admin/dlq/{dlqId}/quarantine
```

---

## Outbox Emergency Recovery

```sql
-- Reset stuck PROCESSING events to NEW (safe — idempotent consumers)
UPDATE outbox_events
SET status = 'NEW', updated_at = NOW()
WHERE status = 'PROCESSING'
AND updated_at < NOW() - INTERVAL '5 minutes';

-- How many events are backed up?
SELECT status, COUNT(*), MIN(created_at), MAX(created_at)
FROM outbox_events
GROUP BY status;
```

---

## Replay Emergency Recovery

```sql
-- Force-fail all stuck RUNNING executions (only if StuckReplayRecovery has not run yet)
UPDATE replay_executions
SET status = 'FAILED',
    completed_at = NOW(),
    error_message = 'Manual force-fail — concurrency cap relief'
WHERE status = 'RUNNING'
AND started_at < NOW() - INTERVAL '30 minutes';

-- Find last cursor to resume from
SELECT id, execution_ref, last_cursor, from_event_id, to_event_id
FROM replay_executions
WHERE status = 'FAILED'
ORDER BY completed_at DESC LIMIT 5;
```

---

## Reconciliation

```bash
# Run reconciliation dry-run
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"dryRun": true}' \
  http://localhost:8080/api/v2/admin/reconciliation/run

# Check for discrepancies
psql -c "SELECT * FROM reconciliation_discrepancies ORDER BY detected_at DESC LIMIT 20;"
```

---

## Projection Rebuild

```bash
# Trigger rebuild for a projection
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  http://localhost:8080/api/v2/admin/projections/{projectionName}/rebuild

# Cancel a running rebuild
curl -s -X POST -H "Authorization: Bearer $ADMIN_TOKEN" \
  http://localhost:8080/api/v2/admin/projections/{projectionName}/rebuild/cancel

# Check progress
psql -c "SELECT projection_name, events_processed, started_at FROM projection_rebuild_log WHERE status='RUNNING';"
```

---

## Key Database Queries

```sql
-- Ledger balance for a merchant
SELECT account_id, SUM(amount) AS balance
FROM ledger_entries
WHERE merchant_id = 'merchant_123'
GROUP BY account_id;

-- Recent payments
SELECT id, status, amount, created_at
FROM payments
WHERE merchant_id = 'merchant_123'
ORDER BY created_at DESC LIMIT 20;

-- Check HikariCP connection counts
SELECT COUNT(*), state FROM pg_stat_activity
WHERE datname = 'payments-ledger'
GROUP BY state;

-- Long-running queries
SELECT pid, now() - query_start AS duration, query
FROM pg_stat_activity
WHERE state = 'active' AND query_start < NOW() - INTERVAL '10 seconds'
ORDER BY duration DESC;
```

---

## Log Grep Patterns

```bash
# Startup invariant failures
grep "STARTUP-INVARIANT" app.log | grep -v "PASS"

# Outbox dispatch failures
grep "OUTBOX.*ERROR\|dispatch.*failed" app.log | tail -20

# Replay events
grep "REPLAY\|replay" app.log | tail -50

# Stuck replay recovery
grep "REPLAY-RECOVERY" app.log

# Replica routing changes
grep "replica" app.log | grep -E "disabl|enabl|lag" | tail -20
```

---

## Grafana Dashboards

| Dashboard | Purpose |
|-----------|---------|
| Payments and Ledger Engine Phase 4 — Operational Resilience | Replay, DLQ, outbox, replica lag, feature flags, JVM |
| Payments and Ledger Engine Payments | Payment funnel, billing, error rates (baseline) |

**Alert rules file**: `src/main/resources/grafana/alerting-rules.yml` (import to Grafana Alerting)
