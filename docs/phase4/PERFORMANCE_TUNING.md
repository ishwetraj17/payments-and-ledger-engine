# Performance Tuning Guide — Payments and Ledger Engine

## Measurement First

Always profile before tuning. The key instruments:
- Prometheus / Grafana: `payments-ledger-phase4-ops-dashboard.json`
- `GET /actuator/metrics` for JVM details
- PostgreSQL `pg_stat_user_tables`, `pg_stat_user_indexes`, `EXPLAIN ANALYZE`
- JVM thread dump: `GET /actuator/threaddump`

---

## 1. Outbox Poll Tuning

### Throughput vs. latency tradeoff
```yaml
app.outbox.poll-interval-ms: 1000   # default
```
- Lower = more DB queries, lower event latency
- Higher = fewer queries, higher event latency
- At 10k/day baseline: 1000 ms is optimal (< 1 new event per second on average)
- Monitor: `rate(outbox_dispatched_total[5m])` vs. `outbox_stuck_age_seconds`

### Batch size
```yaml
app.outbox.page-size: 100
```
Each poll cycle fetches at most `page-size` events in one query, processes them, then returns. Larger batches reduce per-event DB round-trips but hold connections longer. Measure `hikaricp_connections_active{pool="outbox"}` — if < 50%, increasing page-size is safe.

### Index health
The outbox poller uses:
```sql
SELECT * FROM outbox_events WHERE status = 'NEW' ORDER BY created_at LIMIT 100
```
Ensure the index exists:
```sql
CREATE INDEX IF NOT EXISTS idx_outbox_events_status_created
ON outbox_events (status, created_at) WHERE status = 'NEW';
```
Verify it's being used: `EXPLAIN ANALYZE SELECT ...` should show `Index Scan` not `Seq Scan`.

---

## 2. Replay Throughput Tuning

### Page size
```yaml
app.replay.page-size: 100
```
Each checkpoint interval fetches one page of events. The critical path per page:
1. DB query for event range (cursor-keyed: `WHERE id > last_cursor AND id <= to_event_id LIMIT page_size`)
2. For each event: dispatch to handler (in-process), write audit log entry
3. REQUIRES_NEW transaction to checkpoint `last_cursor` in replay_executions

At page_size=100 with simple handlers, expect 500–2000 events/second.

**Bottleneck identification:**
- If audit log writes are slow: check `idx_replay_audit_log_execution_id` index
- If event handler is slow: profile with JVM async profiler — add sampling at `EventReplayService.dispatchEvent`
- If checkpoint writes are slow: check `replay_executions` table size (should stay small)

### Dry-run throughput
Dry-run skips audit log writes and handler dispatch. It measures the raw DB query speed. If dry-run is much faster than live replay, the bottleneck is in handler logic.

---

## 3. Database Query Tuning

### Critical indexes
```sql
-- Verify all performance-critical indexes exist
\d outbox_events
\d replay_executions
\d ledger_entries
\d billing_accounts
```

Essential indexes:
```sql
-- Outbox hot path
CREATE INDEX idx_outbox_events_status_created ON outbox_events (status, created_at) WHERE status = 'NEW';
CREATE INDEX idx_outbox_events_processing_timeout ON outbox_events (status, updated_at) WHERE status = 'PROCESSING';

-- Replay cursor scan
CREATE INDEX idx_replay_executions_status ON replay_executions (status);
CREATE INDEX idx_replay_audit_log_execution_id ON replay_audit_log (execution_id, created_at);

-- Ledger read path
CREATE INDEX idx_ledger_entries_account_created ON ledger_entries (account_id, created_at DESC);

-- DLQ ops
CREATE INDEX idx_dlq_status_created ON dead_letter_queue (status, created_at);
```

### Autovacuum tuning for high-write tables
`outbox_events` has high churn (INSERT + UPDATE status). Default autovacuum thresholds may lag:
```sql
ALTER TABLE outbox_events SET (
  autovacuum_vacuum_scale_factor = 0.01,
  autovacuum_analyze_scale_factor = 0.005
);
```

Check dead tuple accumulation:
```sql
SELECT relname, n_dead_tup, n_live_tup,
       round(n_dead_tup::numeric / GREATEST(n_live_tup,1) * 100, 1) AS dead_pct
FROM pg_stat_user_tables
WHERE n_dead_tup > 1000
ORDER BY n_dead_tup DESC;
```

### Statement timeout
```sql
-- Per-role statement timeout (set in DB, not app)
ALTER ROLE app_user SET statement_timeout = '30000';  -- 30 seconds
```
Prevents runaway queries from holding connections. The scheduler pool should have a longer timeout for legitimate long-running operations:
```yaml
app.datasource.scheduler.connection-init-sql: "SET statement_timeout = '120000'"
```

---

## 4. HikariCP Tuning

### Connection acquisition timeout
```yaml
spring.datasource.hikari.connection-timeout: 5000  # 5 seconds
```
If a thread waits > 5 s for a connection, it fails fast rather than queuing indefinitely. Adjust up only if legitimate spikes are expected.

### Idle connection eviction
```yaml
spring.datasource.hikari.idle-timeout: 600000   # 10 minutes
spring.datasource.hikari.max-lifetime: 1800000  # 30 minutes
```
Prevents stale connections from accumulating after load subsides.

### Connection validation
```yaml
spring.datasource.hikari.connection-test-query: "SELECT 1"
spring.datasource.hikari.keepalive-time: 60000
```

---

## 5. JVM GC Tuning

### G1GC recommended settings
```
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
-XX:G1HeapRegionSize=4m
-XX:InitiatingHeapOccupancyPercent=35
-XX:+UseStringDeduplication
```

### GC pressure signals
- `jvm_gc_pause_seconds_sum` rate > 0.1/s → frequent minor GCs; increase heap
- GC pause > 500 ms → increase `G1HeapRegionSize` or reduce `InitiatingHeapOccupancyPercent`

### Large object allocations
Replay page buffers (100 events × ~2 KB = ~200 KB per page) stay in young gen. At concurrency=3, peak allocation ≈ 600 KB — well within normal young gen. If page-size is increased to 1000, allocations move to old gen; lower `G1HeapRegionSize` to 2m to handle medium objects efficiently.

---

## 6. Read Replica Routing Performance

When replica is active, read traffic splits:
- `WorkloadType.API` and `WorkloadType.OUTBOX` → replica pool
- `WorkloadType.SCHEDULER` and `WorkloadType.RECONCILIATION` → primary pool (consistency required)

Verify routing is effective:
```sql
-- On replica: check active connections
SELECT count(*) FROM pg_stat_activity WHERE datname = 'payments-ledger';

-- On primary: should be lower when replica is healthy
SELECT count(*) FROM pg_stat_activity WHERE datname = 'payments-ledger';
```

If primary is still overloaded despite replica being active: check `db_replica_safe` metric — if 0, replica lag exceeded threshold. See SCALING_GUIDE §4.

---

## 7. Caching Strategy

Currently no application-level cache (by design — FeatureFlagService reads from DB on every check for correctness). Before adding caching:
- Measure DB latency for feature flag reads: `EXPLAIN ANALYZE SELECT flag_value FROM feature_flags WHERE flag_name = $1`
- If < 1 ms (expected with B-tree index on flag_name): no cache needed
- If > 5 ms: add 10-second TTL cache with explicit invalidation on flag update

Ledger balance queries are not cached because they must reflect committed transaction state. Do not add cache to ledger read paths.
