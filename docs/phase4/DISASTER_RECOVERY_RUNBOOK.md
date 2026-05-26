# Disaster Recovery Runbook — FirstClub Payments & Ledger Engine

**RTO target**: 30 minutes for primary DB failover, 4 hours for full cold restore  
**RPO target**: ≤ 5 minutes of committed transaction loss (WAL-based streaming replication)

---

## Scenario 1: Primary Database Host Failure

### Detection
- `ReplicaLagCritical` or `ReplicaDisabledForExtendedPeriod` Grafana alert fires
- Application logs show `connection refused` or `FATAL: role "app_user" does not exist`
- Prometheus `up{job="postgres-primary"}` = 0

### Recovery Steps

1. **Promote replica to primary** (DBA action)
   ```sql
   -- On replica host
   SELECT pg_promote();
   -- Verify
   SELECT pg_is_in_recovery();  -- must return false
   ```

2. **Update application connection string**
   - Set `SPRING_DATASOURCE_URL` environment variable to point to promoted host
   - Rolling restart application instances (no data loss — idempotent outbox + replay)

3. **Verify outbox resumes**
   - Check `outbox_stuck_age_seconds` drops back to < 10 s within 2 poll cycles
   - If stuck: `UPDATE outbox_events SET status='NEW' WHERE status='PROCESSING' AND updated_at < NOW() - INTERVAL '2 minutes'`

4. **Verify no ledger double-posting**
   - Run reconciliation check: `POST /api/v2/admin/reconciliation/run` with dry_run=true
   - Confirm zero discrepancies before re-enabling write traffic

5. **Rebuild replica** once primary is stable (see `TOPOLOGY_FAILOVER.md` for pg_basebackup procedure)

### Expected Downtime
- Write traffic: 2–5 minutes (manual promotion + restart)
- Read traffic: 0 (ReplicaLagDetector already routing reads to primary when lag is detected)

---

## Scenario 2: Application Instance OOM / JVM Crash

### Detection
- `JvmHeapUsageCritical` alert fires
- `replay.stuck.recovered.total` counter increments (StuckReplayRecoveryScheduler detected orphaned RUNNING replay)
- `outbox_stuck_count` rises (OutboxPoller stopped)

### Recovery Steps

1. **Restart application instance**
   - Kubernetes: `kubectl rollout restart deployment/firstclub-payments`
   - Docker Compose: `docker compose restart app`

2. **Check for stuck replay executions**
   ```sql
   SELECT id, execution_ref, started_at, last_cursor
   FROM replay_executions
   WHERE status = 'RUNNING'
   AND started_at < NOW() - INTERVAL '10 minutes';
   ```
   - StuckReplayRecoveryScheduler will auto-fail these within 5–35 minutes of restart
   - To force-fail immediately: `UPDATE replay_executions SET status='FAILED', completed_at=NOW(), error_message='Manual recovery after OOM' WHERE status='RUNNING'`

3. **Re-run interrupted replays from last_cursor**
   ```
   POST /api/v2/admin/replay
   Authorization: Bearer <admin-jwt>
   {
     "fromEventId": <last_cursor>,
     "toEventId": <original_to_event_id>,
     "dryRun": false
   }
   ```

4. **Investigate heap cause**
   - Check heap dump if `-XX:+HeapDumpOnOutOfMemoryError` was set
   - Common cause: large replay with no pagination (check `app.replay.page-size` ≤ 100)
   - Common cause: projection rebuild accumulating all entries in-memory

---

## Scenario 3: DLQ Flood (>1000 entries)

### Detection
- `DlqDepthCritical` alert fires
- `dlq_total_entries > 1000` for 5 minutes

### Recovery Steps

1. **Identify root cause first** — do not bulk-replay without understanding why events failed
   ```sql
   SELECT error_class, COUNT(*), MAX(created_at)
   FROM dead_letter_queue
   GROUP BY error_class
   ORDER BY COUNT(*) DESC;
   ```

2. **Dry-run bulk replay** to assess impact
   ```
   POST /api/v2/admin/dlq/bulk-replay
   Authorization: Bearer <admin-jwt>
   { "dryRun": true, "limit": 50 }
   ```

3. **Fix root cause** (downstream consumer unavailable, schema mismatch, network partition)

4. **Bulk replay in batches of 50**
   ```
   POST /api/v2/admin/dlq/bulk-replay
   { "dryRun": false, "limit": 50 }
   ```
   - Monitor `dlq_total_entries` dropping; pause if error rate rises

5. **Quarantine poison entries**
   - Entries that fail replay twice should be quarantined
   - `POST /api/v2/admin/dlq/{id}/quarantine` with reason

---

## Scenario 4: Outbox Pipeline Stopped

### Detection
- `OutboxBacklogAgeCritical` alert fires (`outbox_stuck_age_seconds > 300` for 5 minutes)
- `OutboxStuckEventsHigh` alert fires (`outbox_stuck_count > 10`)

### Recovery Steps

1. **Check OUTBOX_POLLER_ENABLED feature flag**
   ```sql
   SELECT flag_value FROM feature_flags WHERE flag_name = 'OUTBOX_POLLER_ENABLED';
   ```
   - If `false`: set to `true` via `PUT /api/v2/admin/feature-flags/OUTBOX_POLLER_ENABLED` with `{"value": "true"}`

2. **Check application health**
   - `GET /actuator/health` — all components must be UP
   - Look for `OutboxPoller` thread in thread dump: `GET /actuator/threaddump`

3. **Check for PROCESSING events stuck in transit**
   ```sql
   SELECT COUNT(*), MAX(updated_at)
   FROM outbox_events
   WHERE status = 'PROCESSING'
   AND updated_at < NOW() - INTERVAL '5 minutes';
   ```
   - If > 0: reset to NEW (safe — outbox consumers are idempotent)
   ```sql
   UPDATE outbox_events
   SET status = 'NEW'
   WHERE status = 'PROCESSING'
   AND updated_at < NOW() - INTERVAL '5 minutes';
   ```

4. **Check DB lock contention**
   ```sql
   SELECT pid, query, state, wait_event_type, wait_event
   FROM pg_stat_activity
   WHERE wait_event_type = 'Lock';
   ```

---

## Scenario 5: Projection Rebuild Stuck

### Detection
- `ProjectionRebuildLongRunning` alert fires (rebuild running > 4 hours)

### Recovery Steps

1. **Check rebuild progress**
   ```sql
   SELECT projection_name, events_processed, started_at,
          EXTRACT(EPOCH FROM (NOW() - started_at))/60 AS minutes_elapsed
   FROM projection_rebuild_log
   WHERE status = 'RUNNING';
   ```

2. **Estimate remaining time**
   - If events_processed / elapsed rate projects completion within SLO: let it run

3. **Cancel if stuck**
   ```
   POST /api/v2/admin/projections/{projectionName}/rebuild/cancel
   Authorization: Bearer <admin-jwt>
   ```

4. **Resume from cursor** (if supported by projection)
   - Check `ProjectionRebuildCoordinator` logs for last processed event ID
   - Re-trigger rebuild — it will resume from last checkpoint

---

## Scenario 6: Full Cold Restore from Backup

**Use when**: primary and replica both lost, no promotion path available.

1. Restore latest `pg_dump` to new PostgreSQL instance
2. Replay WAL archives up to latest checkpoint
3. Run Flyway migrations (`mvn flyway:migrate`) to confirm schema matches expected version
4. Start application against restored instance with `app.outbox.on-startup-drain=true`
5. Verify `StartupInvariantValidator` passes
6. Run reconciliation: `POST /api/v2/admin/reconciliation/run` with dry_run=true
7. If discrepancies found: use event replay from `replay_executions` audit trail to re-derive projections
8. Accept ≤ 5-minute RPO gap as per SLA

---

## Contact & Escalation

| Severity | Who to Call | When |
|----------|-------------|------|
| P1 (data loss risk, >30min outage) | On-call + EM + CTO | Immediately |
| P2 (degraded, < 30 min recovery) | On-call | During incident |
| P3 (elevated error rate, no data impact) | On-call | Next business day |
