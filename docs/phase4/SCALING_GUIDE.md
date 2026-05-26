# Scaling Guide — FirstClub Payments & Ledger Engine

## Current Baseline

The platform is tuned for a **single-node** deployment handling ≤ 10,000 events/day. All thresholds and pool sizes below are starting points for this baseline; adjust multipliers as you measure actual throughput.

---

## 1. Vertical Scaling (Single Node)

### JVM Heap
```properties
# application.yml — increase proportionally with event volume
JAVA_OPTS=-Xms512m -Xmx2g -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+HeapDumpOnOutOfMemoryError
```
- Monitor: `jvm_memory_used_bytes{area="heap"} / jvm_memory_max_bytes{area="heap"}`
- Scale up when sustained > 70% heap usage during normal load

### HikariCP Pools
Configured in `application.yml` (4 segmented pools):
```yaml
app.datasource:
  api.maximum-pool-size: 20       # HTTP request threads
  scheduler.maximum-pool-size: 5  # Background schedulers
  outbox.maximum-pool-size: 10    # OutboxPoller + DualDelivery
  reconciliation.maximum-pool-size: 5
```

**Scaling rule**: when any pool sustains > 80% utilisation for > 5 minutes, increase pool size by 25%.  
**Upper bound**: PostgreSQL `max_connections / number_of_app_nodes` — divide total connections budget across all pools.

### PostgreSQL
```sql
-- Check current settings
SHOW max_connections;       -- default 100; typical target: 200–500
SHOW shared_buffers;        -- default 128MB; set to 25% of RAM
SHOW effective_cache_size;  -- set to 75% of RAM
SHOW work_mem;              -- default 4MB; increase for sort-heavy replay queries
```

For a single node with 8 GB RAM:
```
max_connections = 200
shared_buffers = 2GB
effective_cache_size = 6GB
work_mem = 16MB
```

---

## 2. Outbox Throughput Scaling

### Poll interval tuning
```yaml
app.outbox.poll-interval-ms: 1000   # baseline: 1 event/s steady state
# For 10k events/day (≈ 0.12/s): 1000 ms is fine
# For 100k events/day (≈ 1.2/s): 200 ms
# For 1M events/day (≈ 12/s): 50 ms + outbox sharding
```

### Page size
```yaml
app.outbox.page-size: 100   # events per poll cycle
```
Increase to 500 for higher throughput; keep memory budget in mind (each OutboxEvent ≈ 2 KB).

### Outbox sharding (>100k events/day)
`OutboxShardedPoller` with `ConsistentHashRing` is already implemented. To activate:
```yaml
app.outbox.sharding.enabled: true
app.outbox.sharding.shard-count: 4
```
Each shard is an independent poll loop — run 1 poller thread per shard.

---

## 3. Replay Throughput Scaling

### Page size
```yaml
app.replay.page-size: 100  # events fetched per checkpoint interval
```
- Larger pages = faster replay, higher memory pressure per JVM thread
- Do not exceed 500 without measuring heap impact
- At 100 events/page, expect ≈ 1000–5000 events/second depending on event complexity

### Concurrency cap
```java
// EventReplayService.java
private static final int MAX_CONCURRENT_REPLAYS = 3;
```
Increase only when:
- Replay pool HikariCP utilisation is < 50% under full concurrency
- JVM heap is < 60% under full concurrency
- Replays are genuinely independent (different event ranges, different projections)

### Parallelising large replays
For very large event ranges (>1M events), split manually:
```
POST /api/v2/admin/replay {"fromEventId": 1,       "toEventId": 250000}
POST /api/v2/admin/replay {"fromEventId": 250001,   "toEventId": 500000}
POST /api/v2/admin/replay {"fromEventId": 500001,   "toEventId": 750000}
```
This runs up to 3 concurrently (cap = 3).

---

## 4. Read Replica Scaling

### Current state
`ReplicaLagDetector` polls `pg_stat_replication` every 10 seconds and routes reads to replica when lag ≤ threshold. Hysteresis requires 3 consecutive safe readings before failback (prevents oscillation).

### Multi-replica (future)
The current detector is single-replica. To support N replicas:
1. Add weighted round-robin in `ReplicaLagDetector.selectReadTarget()`
2. Exclude replicas with `lag > threshold` from the selection pool
3. Each application node independently tracks replica health

### Read-heavy workloads
For report queries (reconciliation, audit exports):
- Route exclusively to replica: `@WorkloadType(RECONCILIATION)` annotation already routes to reconciliation pool
- Add dedicated replica connection string for report pool when replica count > 1

---

## 5. Horizontal Scaling (Multiple App Nodes)

### What works today without changes
- HTTP API: stateless, load-balance freely across nodes
- Replay pipeline: use distributed lock (DB advisory lock) to prevent split-brain — already implemented via `pg_try_advisory_lock` in `EventReplayService`
- DLQ: safe to process from multiple nodes (idempotent consumer guard)

### What requires configuration for multi-node
- **OutboxPoller**: each node polls independently. With sharding enabled, assign shard ranges via environment variable per node:
  ```yaml
  app.outbox.sharding.node-id: ${NODE_ID}  # 0, 1, 2, ...
  app.outbox.sharding.node-count: ${NODE_COUNT}
  ```
- **Schedulers**: only one node should run each scheduler. Use ShedLock or Spring Integration leader election:
  ```java
  @SchedulerLock(name = "reconciliationScheduler", lockAtMostFor = "10m")
  ```
- **Feature flags**: read from DB on every check — already correct, no cache invalidation needed across nodes

### Session affinity
Not required. All state is in PostgreSQL. Any node can serve any request.

---

## 6. Scaling Kafka / CDC Path

When migrating from polling to Kafka (`DUAL` or `KAFKA_ONLY` mode):
- Set `app.outbox.delivery-mode=DUAL` during ramp-up (see CDC_KAFKA_MIGRATION.md)
- Consumer group parallelism: match partition count to consumer thread count
- Increase `app.outbox.kafka.max-poll-records` to 500 for high-throughput consumers
- Monitor consumer group lag via `kafka_consumer_lag_sum` metric

---

## 7. Capacity Planning Formula

For N events/day:

| Resource | Formula | At 10k/day | At 100k/day | At 1M/day |
|----------|---------|-----------|------------|---------|
| JVM heap | `max(512MB, N * 0.1 KB)` | 512 MB | 512 MB | 1 GB |
| DB IOPS | `N * 5 IOPS / 86400` | ~1 IOPS | ~6 IOPS | ~60 IOPS |
| Outbox poll rate | `N / 86400 * 1.5` | 0.17/s | 1.7/s | 17/s |
| Replica lag risk | Low | Low | Medium | High |

At **1M events/day**: enable outbox sharding (4 shards), increase JVM heap to 2 GB, enable at least 1 replica, review statement timeouts.
