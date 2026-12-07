# Topology Failover Procedures

## Architecture

```
              ┌─────────────────┐
              │  Application    │
              │  (Spring Boot)  │
              └────────┬────────┘
                       │ route decision
            ┌──────────┴──────────┐
            │                     │
     ┌──────▼──────┐      ┌──────▼──────┐
     │  Primary DB  │      │  Replica DB  │
     │  (writes)    │      │  (reads)     │
     └─────────────┘      └─────────────┘
         ▲ streaming replication ────────┘
```

## Replica lag monitoring

The `ReplicaLagDetector` polls `pg_stat_replication.replay_lag` every 10s.

Key metrics:
- `db.replica.replay_lag.seconds` — used for routing decisions
- `db.replica.write_lag.seconds` — informational only
- `db.replica.safe` — 1 if replica is routing-eligible, 0 if fallen back to primary

## Automatic fallback

When `replay_lag > app.datasource.replica.max-lag-seconds` (default 30s):
1. `ReplicaLagDetector` sets `replicaRegistered=false` on `PoolSegmentedDataSource`
2. All read-routed queries fall back to primary
3. A `REPLICA_LAG_EXCEEDED` event is recorded in `topology_events`
4. Alert fires on `db.replica.safe == 0` for > 2 minutes

**Recovery hysteresis:** The replica is re-enabled only after 3 consecutive safe readings (default). Configure via `app.datasource.replica.recovery-cycles`.

## Scheduled maintenance (planned replica downtime)

1. Disable replica routing before maintenance:
   ```sql
   -- Set lag well above threshold so detector auto-disables
   -- OR: manually disable via property override and rolling restart
   ```

2. Monitor `db.replica.safe` in Grafana to confirm fallback is active.

3. Perform maintenance.

4. After replica rejoins replication:
   - Lag will drop below threshold after at most `recovery-cycles × 10s` (default 30s)
   - Replica routing auto-restores
   - `REPLICA_LAG_RECOVERED` event recorded in `topology_events`

## Unplanned replica failure

1. `ReplicaLagDetector` detects lag spike within 10s (next check interval)
2. Auto-fallback to primary within one check cycle
3. Alert fires on `db.replica.safe == 0`

**Operator actions:**
```bash
# Check topology event log
curl "https://api.payments-ledger.io/admin/topology/events" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# Acknowledge the event after investigating
curl -X POST "https://api.payments-ledger.io/admin/topology/events/42/acknowledge" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# Check overall topology health
curl "https://api.payments-ledger.io/admin/topology/health" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Primary failover (manual)

This deployment uses a static topology (`StaticDatabaseTopologyProvider`). Primary failover is **not automated**.

Steps for manual primary failover:
1. Promote the replica to primary in your PostgreSQL HA tool (Patroni / AWS RDS Multi-AZ)
2. Update `app.datasource.primary.url` and `app.datasource.replica.url` in your secret store
3. Perform a rolling restart of the application pods
4. Verify connectivity: `GET /actuator/health`
5. Verify the new primary accepts writes: execute a test payment intent creation

**For AWS RDS Multi-AZ:** The DNS endpoint auto-updates after failover. If the application uses the RDS cluster endpoint, reconnection is automatic once the old connections time out (HikariCP `max-lifetime=1800000ms` ensures connections are recycled within 30 minutes).

## Split-brain prevention

The `StaticDatabaseTopologyProvider` does not implement split-brain detection. Assumptions:
- Only one primary exists at any time (guaranteed by your HA layer)
- The application never writes to a replica (enforced by `PoolSegmentedDataSource` which routes mutations to primary only)
- Replica reads during high lag are acceptable for projection queries

If split-brain is a concern, configure `@ForcePrimary` on all financial decision queries (balance checks, payment state reads). See `ForcePrimaryAspect`.

## RPO/RTO estimates

| Scenario | RPO | RTO |
|----------|-----|-----|
| Replica failure | 0 (no data loss — reads fall back to primary) | < 30s (auto-fallback) |
| Primary failure (planned) | 0 (all writes drained) | 5–15 min (manual failover + restart) |
| Primary failure (unplanned) | Replication lag at time of failure (typically < 30s) | 10–30 min (diagnosis + promote + restart) |
| Full AZ loss (RDS Multi-AZ) | RPO matches replication lag | RTO ~2 min (AWS promotes standby automatically) |

## Replay after regional outage

After a regional outage where events may have been lost or not delivered:
1. Identify the event ID range covering the outage window
2. Run a dry-run replay to see what would be replayed
3. Execute replay (see `REPLAY_RUNBOOK.md`)
4. Monitor projection consistency: `GET /api/v2/admin/projections/consistency`
