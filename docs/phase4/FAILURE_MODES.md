# Failure Modes Catalogue — FirstClub Payments & Ledger Engine

Each entry describes what fails, how it's detected, the blast radius, and the automatic or manual recovery path.

---

## FM-01: JVM OOM / Crash During Active Replay

**Component**: EventReplayService  
**Trigger**: Large replay page allocation + other heap pressure exceeds `-Xmx`  
**What breaks**: RUNNING replay execution left in DB; concurrency cap blocks all future replays (cap = 3)  
**Detection**: `JvmHeapUsageCritical` alert; `ReplayStuckExecutionRecovered` alert fires after StuckReplayRecoveryScheduler runs (up to 35 min later); `replay_stuck_recovered_total` increments  
**Blast radius**: No new replays accepted until stuck slot is recovered; existing events/payments unaffected  
**Auto-recovery**: StuckReplayRecoveryScheduler runs every 30 min (5 min initial delay); force-fails RUNNING executions older than 4 h  
**Manual recovery**: `UPDATE replay_executions SET status='FAILED' WHERE status='RUNNING'`; re-run from `last_cursor` in error message  
**Prevention**: Limit `app.replay.page-size ≤ 100`; set `-XX:+HeapDumpOnOutOfMemoryError`; add JVM heap alert at 85%

---

## FM-02: DB Primary Host Failure

**Component**: All DB-connected components  
**Trigger**: PostgreSQL primary node crashes or becomes unreachable  
**What breaks**: All writes fail; reads eventually fail when primary connection pool exhausts retries  
**Detection**: `db_up{instance="primary"}` = 0; `ApiErrorRateCritical` fires; application logs `Connection refused`  
**Blast radius**: Total write outage until failover; reads continue if replica was healthy and app can reconnect  
**Auto-recovery**: None automatic — requires DBA to promote replica (see DISASTER_RECOVERY_RUNBOOK §1)  
**Manual recovery**: Promote replica, update `SPRING_DATASOURCE_URL`, rolling restart  
**Prevention**: Streaming replication with hot standby; Patroni or similar HA manager for automatic promotion

---

## FM-03: Outbox Poller Stopped

**Component**: OutboxPoller / OutboxShardedPoller  
**Trigger**: `OUTBOX_POLLER_ENABLED` feature flag set to false; JVM crash; unhandled exception in poll loop  
**What breaks**: New outbox events remain in `NEW` state indefinitely; downstream consumers receive no new events  
**Detection**: `OutboxBacklogAgeCritical` alert (`outbox_stuck_age_seconds > 300` for 5 min)  
**Blast radius**: All downstream event consumers (webhooks, billing, reconciliation) stall; no data corruption  
**Auto-recovery**: None — OutboxPoller has exponential backoff on transient errors but does not auto-restart after kill  
**Manual recovery**: Re-enable feature flag; or restart app instance  
**Prevention**: Supervise poll loop thread; health check endpoint that monitors `outbox_stuck_age_seconds`

---

## FM-04: Outbox PROCESSING Events Leaked

**Component**: OutboxPoller  
**Trigger**: App crash after setting event `status=PROCESSING` but before sending or confirming delivery  
**What breaks**: Events stuck in PROCESSING; poller skips them on next cycle (not NEW); they accumulate as ghost events  
**Detection**: `outbox_stuck_count > 10` (OutboxStuckEventsHigh alert); events with `status=PROCESSING` and `updated_at` > 5 min ago  
**Blast radius**: Event delivery gap; downstream consumers miss the leaked events until manually recovered  
**Auto-recovery**: None in current implementation  
**Manual recovery**: `UPDATE outbox_events SET status='NEW' WHERE status='PROCESSING' AND updated_at < NOW() - INTERVAL '5 minutes'`  
**Prevention**: Add OutboxProcessingTimeoutScheduler to auto-reset stale PROCESSING rows (future work)

---

## FM-05: DLQ Flood

**Component**: DLQ  
**Trigger**: Downstream consumer unavailable for extended period; schema mismatch causes repeated dispatch failures  
**What breaks**: DLQ fills; `dlq_total_entries` grows; events may be lost if DLQ retention expires  
**Detection**: `DlqDepthCritical` (>1000 for 5 min); `DlqDepthHigh` (>100 for 10 min)  
**Blast radius**: Events not delivered to consumers; no financial data corruption (events are safely stored)  
**Auto-recovery**: None — DLQ does not auto-replay  
**Manual recovery**: Fix downstream consumer; use bulk-replay API (dry_run first); quarantine poison entries  
**Prevention**: Monitor consumer health separately; set DLQ retention alarm at 24 h (`DlqAgeExceedsDay`)

---

## FM-06: Replica Lag Causes Read Amplification on Primary

**Component**: ReplicaLagDetector, DB routing  
**Trigger**: Replica host slow (network partition, disk I/O saturation) → lag exceeds threshold (30 s default)  
**What breaks**: All reads routed to primary; primary may overload under combined read+write load  
**Detection**: `ReplicaLagHigh` (>30 s for 5 min); `ReplicaLagCritical` (>120 s for 2 min); `db_replica_safe = 0`  
**Blast radius**: Increased primary load; may cascade to `ApiP99LatencyHigh` or connection pool exhaustion  
**Auto-recovery**: ReplicaLagDetector re-enables replica routing after 3 consecutive safe lag readings (hysteresis guard)  
**Manual recovery**: Fix replica host; hysteresis will auto-restore routing  
**Prevention**: Alert on replica host disk I/O separately; size replica to handle full read traffic as failsafe

---

## FM-07: Ledger Double-Posting

**Component**: EventReplayService, downstream ledger consumer  
**Trigger**: Replay of events that were already applied to the ledger (e.g., replaying events that succeeded live)  
**What breaks**: Ledger entries duplicated; balances inflated or deflated  
**Detection**: Reconciliation run shows discrepancies (`POST /api/v2/admin/reconciliation/run`); balance assertions fail  
**Blast radius**: Financial integrity violation — **highest severity**  
**Auto-recovery**: Idempotency guards in ledger consumer prevent double-apply if idempotency key is checked correctly  
**Manual recovery**: Identify duplicate entries; reverse via compensating ledger entries; audit via `replay_audit_log`  
**Prevention**: Always check `replay_audit_log` before re-running a replay on an already-live event range; use `dryRun=true` first; never replay without understanding the target range

---

## FM-08: Projection Rebuild Stuck

**Component**: ProjectionRebuildCoordinator  
**Trigger**: Scan thread OOM; DB lock held by another query; event handler throws unretried exception  
**What breaks**: Projection data stale; queries against projection table return outdated results  
**Detection**: `ProjectionRebuildLongRunning` alert (>4 h)  
**Blast radius**: Read-model queries return stale data; writes unaffected; no financial corruption  
**Auto-recovery**: None — rebuild does not self-heal  
**Manual recovery**: Cancel via `POST /api/v2/admin/projections/{name}/rebuild/cancel`; re-trigger from checkpoint  
**Prevention**: Monitor rebuild progress rate; alert if `projection_rebuild_events_processed_total` rate = 0 while rebuild is active

---

## FM-09: Feature Flag Table Unavailable

**Component**: FeatureFlagService  
**Trigger**: DB unreachable; `feature_flags` table corrupted  
**What breaks**: All feature flag reads fail; dependent features (outbox poller, dual delivery mode) fall back to defaults  
**Detection**: `ApiErrorRateCritical` spike; log lines `[FEATURE-FLAG] Failed to read flag`  
**Blast radius**: Dependent features run on hardcoded defaults — may be incorrect for current deployment state  
**Auto-recovery**: FeatureFlagService retries on next request; no persistent state cached  
**Manual recovery**: Restore DB connectivity; verify `feature_flags` table contains expected rows  
**Prevention**: Keep feature_flags table on primary only (it is a write-light, read-heavy table); add readiness check

---

## FM-10: Concurrent Replay Concurrency Cap Deadlock

**Component**: EventReplayService  
**Trigger**: 3 concurrent replays running; all 3 become stuck (FM-01); new replays rejected with 429  
**What breaks**: No replay operations possible until slots are freed  
**Detection**: `ReplayConcurrencyCapSustained` alert; `replay_active = 3` for > 15 min  
**Blast radius**: Operators cannot run emergency replays; no data corruption  
**Auto-recovery**: StuckReplayRecoveryScheduler frees slots after `stuckThresholdHours` (default 4 h)  
**Manual recovery**: Immediate slot recovery: `UPDATE replay_executions SET status='FAILED' WHERE status='RUNNING'`  
**Prevention**: Monitor `replay_active`; set alerting at cap=3 sustained > 15 min (already implemented)
