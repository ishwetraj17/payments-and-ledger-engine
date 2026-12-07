# Event Replay Operational Runbook

## When to replay

Replay is appropriate when:
- A handler bug caused incorrect state transitions and needs to be re-applied
- An outage caused events to be missed by downstream systems
- A projection rebuild requires re-driving events through the listener

**Do NOT replay** when:
- The event type has a `BLOCKED` replay policy (e.g. `REFUND_ISSUED`)
- You are unsure whether the handler is idempotent
- The event was already replayed (tracked by `originalEventId` on the replay event row)

## Prerequisites

1. Confirm the handler bug is fixed (or handler is idempotent)
2. Identify the event ID range to replay (`from`, `to`)
3. Have `ADMIN` role credentials

## Step 1: Dry run

Always run with `dryRun=true` first to see what would be replayed:

```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/events/replay" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -d "fromEventId=12000&toEventId=12500&eventType=INVOICE_CREATED&dryRun=true"
```

Response includes:
```json
{
  "executionId": 42,
  "executionRef": "uuid-here",
  "replayed": 45,
  "blocked": 3,
  "failed": 0,
  "dryRun": true
}
```

## Step 2: Validate the policy

Check the effective policy for the event type:
```bash
curl "https://api.payments-ledger.io/api/v2/admin/replay-policies/INVOICE_CREATED" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Expected: `"policy": "IDEMPOTENT_ONLY"` — safe to replay once per event.

## Step 3: Execute replay

```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/events/replay" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -d "fromEventId=12000&toEventId=12500&eventType=INVOICE_CREATED&dryRun=false"
```

## Step 4: Monitor progress

Poll the execution status:
```bash
curl "https://api.payments-ledger.io/api/v2/admin/events/replay/42" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Status lifecycle: `RUNNING` → `DONE` | `FAILED` | `CANCELLED`

The `lastCursor` field shows the last event ID processed — use this to resume after a crash.

## Step 5: Resume after crash

If the execution failed mid-way, find the `lastCursor` and start a new execution from `lastCursor + 1`:
```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/events/replay" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -d "fromEventId=12340&toEventId=12500&eventType=INVOICE_CREATED"
```

## Cancellation

Cancel an in-flight replay:
```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/events/replay/42/cancel" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

The execution will stop at the next page boundary (every 200 events). Already-replayed events are **not** rolled back.

## Concurrency limits

At most 3 replay executions can run concurrently. The API returns HTTP 500 if the cap is exceeded. Wait for one to complete or cancel it before starting another.

## Policy management

Block a dangerous event type permanently:
```bash
curl -X PUT "https://api.payments-ledger.io/api/v2/admin/replay-policies/PAYMENT_REFUNDED" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"policy": "BLOCKED", "reason": "External refund processor already executed — replay would double-refund"}'
```

Allow replay of a previously blocked type (after verifying handler idempotency):
```bash
curl -X PUT "https://api.payments-ledger.io/api/v2/admin/replay-policies/PAYMENT_REFUNDED" \
  -H "Authorization: Bearer $ADMIN_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"policy": "IDEMPOTENT_ONLY", "reason": "Handler now idempotent after fix in PR #1234"}'
```

## Rollback

There is no automated rollback for replay. Replayed events are stored as new rows with `replayed=true` and `originalEventId` pointing to the source. To "undo" a replay:
1. Identify the replay event rows (`SELECT * FROM domain_events WHERE replayed=true AND original_event_id BETWEEN 12000 AND 12500`)
2. If the handler produced incorrect state, fix the state directly (do not delete the event rows — the event log is append-only)
3. Issue compensating events if needed
