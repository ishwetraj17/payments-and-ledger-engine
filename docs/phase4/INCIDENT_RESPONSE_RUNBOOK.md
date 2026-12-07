# Incident Response Runbook — Payments and Ledger Engine

## Alert → Runbook Map

| Alert Name | Severity | Section |
|-----------|---------|---------|
| OutboxBacklogAgeCritical | P1 | §3 Outbox |
| DlqDepthCritical | P1 | §4 DLQ |
| ApiErrorRateCritical | P1 | §5 API |
| JvmHeapUsageCritical | P1 | §6 JVM |
| ReplicaLagCritical | P1 | §7 DB |
| OutboxBacklogAgeWarning | P2 | §3 Outbox |
| ReplayExecutionFailed | P2 | §2 Replay |
| ReplayStuckExecutionRecovered | P2 | §2 Replay |
| ReplayConcurrencyCapSustained | P2 | §2 Replay |
| DlqDepthHigh | P2 | §4 DLQ |
| DlqAgeExceedsDay | P2 | §4 DLQ |
| ApiErrorRateHigh | P2 | §5 API |
| JvmHeapUsageHigh | P2 | §6 JVM |
| ThreadPoolExhaustion | P2 | §6 JVM |
| ReplicaLagHigh | P2 | §7 DB |
| ReplicaDisabledForExtendedPeriod | P2 | §7 DB |
| ProjectionRebuildLongRunning | P2 | §8 Projection |

---

## §1 — Incident Lifecycle

```
Alert fires
  → Acknowledge in PagerDuty (< 5 min for P1, < 30 min for P2)
  → Open incident Slack channel: #inc-YYYYMMDD-<brief>
  → Identify Incident Commander (IC) and scribe
  → Diagnose using this runbook
  → Mitigate / resolve
  → Post-incident: update FAILURE_MODES.md if new failure class discovered
```

**P1 communication cadence**: Update Slack every 10 minutes.  
**P2 communication cadence**: Update Slack at start and resolution.

---

## §2 — Replay Pipeline Incidents

### ReplayExecutionFailed
1. Find the failed execution:
   ```sql
   SELECT id, execution_ref, error_message, from_event_id, to_event_id, last_cursor
   FROM replay_executions
   WHERE status = 'FAILED'
   ORDER BY completed_at DESC
   LIMIT 5;
   ```
2. Read `error_message` — common causes:
   - `OptimisticLockException` → downstream consumer conflict; safe to retry from `last_cursor`
   - `DataIntegrityViolationException` → event data issue; check `replay_audit_log` for FAILED outcome entries
   - `SocketTimeoutException` → transient network; retry from `last_cursor`
3. Retry if root cause is transient:
   ```
   POST /api/v2/admin/replay
   { "fromEventId": <last_cursor>, "toEventId": <original_to>, "dryRun": false }
   ```

### ReplayStuckExecutionRecovered
1. StuckReplayRecoveryScheduler auto-recovered an orphaned RUNNING execution (JVM crash / OOM).
2. Check what was running at the time:
   ```sql
   SELECT id, execution_ref, started_at, last_cursor, error_message
   FROM replay_executions
   WHERE status = 'FAILED'
   AND error_message LIKE '%Stuck execution recovered%'
   ORDER BY completed_at DESC LIMIT 3;
   ```
3. Investigate JVM logs around `started_at` for OOM / crash signals.
4. If replay must complete: re-submit from `last_cursor` in error_message.

### ReplayConcurrencyCapSustained
1. List active replays:
   ```sql
   SELECT id, execution_ref, from_event_id, to_event_id, last_cursor, started_at
   FROM replay_executions WHERE status = 'RUNNING'
   ORDER BY started_at;
   ```
2. Cancel non-urgent replays:
   ```
   DELETE /api/v2/admin/replay/{executionRef}
   Authorization: Bearer <admin-jwt>
   ```
3. If all 3 are legitimate and stuck > 4 h: StuckReplayRecovery will auto-resolve within its next 30-min cycle. To force immediate resolution:
   ```sql
   UPDATE replay_executions SET status='FAILED', completed_at=NOW(),
     error_message='Manual recovery — concurrency cap relief'
   WHERE status='RUNNING' AND id = <specific_id>;
   ```

---

## §3 — Outbox Pipeline Incidents

### OutboxBacklogAgeCritical (P1)
**Immediate actions (first 5 minutes):**
1. Check feature flag: `SELECT flag_value FROM feature_flags WHERE flag_name='OUTBOX_POLLER_ENABLED'`
   - If false: `PUT /api/v2/admin/feature-flags/OUTBOX_POLLER_ENABLED {"value":"true"}`
2. Check app health: `GET /actuator/health`
3. Check for PROCESSING-stuck events:
   ```sql
   SELECT COUNT(*) FROM outbox_events WHERE status='PROCESSING'
   AND updated_at < NOW() - INTERVAL '5 minutes';
   ```
   - If > 0: `UPDATE outbox_events SET status='NEW' WHERE status='PROCESSING' AND updated_at < NOW() - INTERVAL '5 minutes'`

**If still stuck after 5 minutes:**
4. Restart app instance (see DISASTER_RECOVERY_RUNBOOK §2)
5. Escalate to P1 if outbox age > 10 minutes

### OutboxSlaBreachRateHigh (P2)
- Events are being dispatched but some miss SLA
- Check DLQ for failed dispatch attempts: `SELECT COUNT(*) FROM dead_letter_queue WHERE created_at > NOW() - INTERVAL '10 minutes'`
- Check downstream consumer latency — not an outbox problem if consumer is slow

---

## §4 — DLQ Incidents

### DlqDepthCritical (P1)
1. **Do not bulk-replay without diagnosis.**
2. Find top error classes:
   ```sql
   SELECT error_class, COUNT(*) FROM dead_letter_queue
   GROUP BY error_class ORDER BY COUNT(*) DESC LIMIT 10;
   ```
3. If error is `CONNECTION_REFUSED` to downstream: fix downstream first, then bulk replay
4. If error is `SCHEMA_MISMATCH`: investigate consumer schema versioning before replay
5. Bulk replay in batches after root cause fixed:
   ```
   POST /api/v2/admin/dlq/bulk-replay {"dryRun": false, "limit": 50}
   ```
6. Monitor `dlq_total_entries` decreasing

### DlqAgeExceedsDay (P2)
- Low urgency but must be triaged within 4 hours
- Aged DLQ entries represent potentially undelivered business events
- Same diagnosis procedure as DlqDepthCritical

---

## §5 — API Incidents

### ApiErrorRateCritical (P1)
1. Check recent application logs for exceptions:
   ```
   grep ERROR app.log | tail -50
   ```
2. Check specific failing endpoints:
   ```
   rate(http_server_requests_seconds_count{status=~"5..",job="payments-ledger"}[1m]) by (uri)
   ```
3. Common causes:
   - DB connectivity: check `db_replica_safe` and HikariCP pool
   - OOM: check `jvm_memory_used_bytes{area="heap"}`
   - Deadlock: check `pg_stat_activity` for lock waits
4. If a specific endpoint is the culprit: consider rate limiting or temporarily disabling via feature flag

### ApiP99LatencyHigh (P2)
1. Check which endpoints are slow:
   ```
   histogram_quantile(0.99, rate(http_server_requests_seconds_bucket{job="payments-ledger"}[5m])) by (uri)
   ```
2. Common causes:
   - Replica lag forcing reads to primary (check `db_replica_safe`)
   - Missing index on hot query (check `pg_stat_user_tables` for seq scans)
   - GC pressure (check `jvm_gc_pause_seconds`)

---

## §6 — JVM Incidents

### JvmHeapUsageCritical (P1)
1. Immediate: restart instance to prevent OOM kill
   ```
   kubectl rollout restart deployment/payments-ledger-payments
   ```
2. Preserve heap dump if `-XX:+HeapDumpOnOutOfMemoryError` configured
3. Post-restart: investigate heap dump with Eclipse MAT or VisualVM
4. Common cause: large replay page accumulating in-memory — check `app.replay.page-size` (should be ≤ 100)

### ThreadPoolExhaustion (P2)
1. Identify which pool: `hikaricp_connections_active / hikaricp_connections_max by (pool)`
2. Find long-running transactions:
   ```sql
   SELECT pid, now() - xact_start AS duration, query, state
   FROM pg_stat_activity
   WHERE xact_start IS NOT NULL
   ORDER BY duration DESC LIMIT 10;
   ```
3. Kill long-running transactions if safe:
   ```sql
   SELECT pg_terminate_backend(<pid>);
   ```
4. If sustained: increase pool size via config (requires restart) — see SCALING_GUIDE

---

## §7 — DB / Replica Incidents

### ReplicaLagCritical (P1)
1. Verify replica host is running: `ssh replica-host systemctl status postgresql`
2. Check replication on primary:
   ```sql
   SELECT client_addr, state, write_lag, flush_lag, replay_lag
   FROM pg_stat_replication;
   ```
3. Application auto-routes reads to primary when lag > threshold (hysteresis guard requires 3 consecutive safe readings before failback)
4. If replica host is down: see DISASTER_RECOVERY_RUNBOOK §1 for full failover procedure

---

## §8 — Projection Rebuild Incidents

### ProjectionRebuildLongRunning (P2)
1. Assess progress:
   ```sql
   SELECT projection_name, events_processed, started_at
   FROM projection_rebuild_log WHERE status='RUNNING';
   ```
2. If throughput is non-zero and ETA is acceptable: monitor only
3. If throughput = 0 for > 10 minutes: cancel and investigate
   ```
   POST /api/v2/admin/projections/{name}/rebuild/cancel
   ```

---

## Post-Incident Template

```markdown
## Incident Summary

**Date**: YYYY-MM-DD  
**Duration**: X minutes  
**Severity**: P1 / P2  
**Impact**: [describe user/data impact]

## Timeline
- HH:MM Alert fired
- HH:MM IC assigned
- HH:MM Root cause identified: [...]
- HH:MM Mitigation applied: [...]
- HH:MM All-clear

## Root Cause
[1-3 sentences]

## Action Items
- [ ] [Owner] Fix / prevent recurrence
- [ ] [Owner] Update monitoring if gap detected
- [ ] [Owner] Update FAILURE_MODES.md
```
