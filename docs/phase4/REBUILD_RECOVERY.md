# Projection Rebuild Recovery Guide

## When to rebuild

Trigger a projection rebuild when:
- A projection update bug caused stale or incorrect data
- A schema migration added new columns that projections need to populate
- A projection falls behind and the lag is unacceptable

**Do NOT rebuild** when:
- The live table is correct — a rebuild is destructive (replaces all rows)
- A rebuild is already in progress for the same projection

## Supported projections

```
customer_billing_summary
merchant_daily_kpi
subscription_status
invoice_summary
payment_summary
recon_dashboard
customer_payment_summary
ledger_balance
merchant_revenue
```

## Step 1: Start a rebuild

```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/projections/rebuild" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"projectionName": "ledger_balance"}'
```

Response:
```json
{"executionId": 17, "projectionName": "ledger_balance", "status": "PENDING"}
```

## Step 2: Monitor progress

During rebuild, the API adds `X-Projection-Rebuilding: true` to all responses.

```bash
curl "https://api.payments-ledger.io/api/v2/admin/projections/rebuild/17" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Status lifecycle: `PENDING` → `BUILDING` → `DONE` | `FAILED`

## Step 3: Check staleness

```bash
curl "https://api.payments-ledger.io/api/v2/admin/projections/lag" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Concurrent rebuild prevention

Only one rebuild can run per projection at a time. The API returns HTTP 500 with:
```json
{"error": "A rebuild is already BUILDING for projection 'ledger_balance' (executionId=16)"}
```

## Failed rebuild recovery

If a rebuild fails (`status=FAILED`):
1. Check `errorMessage` in the execution record
2. Fix the root cause (e.g. DB constraint violation, OOM during scan)
3. Start a new rebuild — the failed execution record is retained for diagnosis

```bash
# List recent rebuild executions for a projection
curl "https://api.payments-ledger.io/api/v2/admin/projections/rebuild/list?projection=ledger_balance" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Shadow table state after partial swap failure

If `ShadowTableManager.atomicSwap()` fails at step 2 (shadow→live rename), the live table
is renamed to `{live}_old` but the shadow has not been promoted. Recovery:

```sql
-- Step 1: check what tables exist
SELECT tablename FROM pg_tables WHERE tablename LIKE '%ledger_balance%';

-- If live_old exists but live is missing:
ALTER TABLE ledger_balance_projection_old RENAME TO ledger_balance_projection;
-- Then retry the rebuild from scratch
```

The rebuild execution record will be in `FAILED` state with the error message indicating which step failed.

## Read consistency during rebuild

- All API responses carry `X-Projection-Rebuilding: true` during active rebuilds
- Consumers should not cache projection data when this header is present
- After rebuild completes the header is removed and data is fresh

## Rebuild rollback

There is no automated rollback for completed rebuilds. If a rebuild produces incorrect data:
1. Identify when the bad data was written (check `projection_rebuild_executions.completed_at`)
2. Restore from a pre-rebuild snapshot if available
3. Or start another rebuild after fixing the underlying bug

Recommendation: take a PostgreSQL pg_dump of the projection table before each rebuild in production.

## Metrics

```
projection.rebuild.started{projection="ledger_balance"}
projection.rebuild.completed{projection="ledger_balance",outcome="success"}
projection.rebuild.completed{projection="ledger_balance",outcome="failure"}
```
