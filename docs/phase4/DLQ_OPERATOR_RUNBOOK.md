# DLQ Operator Runbook

## DLQ types

| DLQ | Table | API prefix |
|-----|-------|-----------|
| Outbox DLQ | `dead_letter_messages` | `/api/v2/admin/dlq/outbox/` |
| Webhook DLQ | `webhook_dlq` | `/api/v2/admin/dlq/webhook/` |

The Unified DLQ API at `/api/v2/admin/dlq` provides a single view across both.

## Failure classifications

| Class | Meaning | Recommended action |
|-------|---------|-------------------|
| `TRANSIENT` | Temporary infrastructure failure (network, timeout) | Bulk replay after the downstream recovers |
| `PERMANENT` | Unrecoverable payload error | Investigate, fix handler, replay individually |
| `BUSINESS_REJECTED` | Business rule violation | Review manually; do not replay blindly |
| `EXTERNAL_DEPENDENCY` | External service unavailable | Wait for dependency; replay when available |
| `UNKNOWN` | Unclassified | Treat as PERMANENT until investigation |

## Alerting thresholds

Prometheus alerts fire when:
- `DlqOldestOutboxEventStale`: oldest outbox DLQ entry is > 24h old
- `DlqOldestWebhookEventStale`: oldest webhook DLQ entry is > 24h old

## Step 1: Assess DLQ state

```bash
# Summary by failure class (both queues)
curl "https://api.payments-ledger.io/api/v2/admin/dlq/summary" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# All entries older than 6h
curl "https://api.payments-ledger.io/api/v2/admin/dlq/outbox/old?olderThanHours=6" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Step 2: Bulk replay TRANSIENT entries

For TRANSIENT failures after the downstream recovers:

```bash
# Dry run first
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/bulk-replay?failureClass=TRANSIENT&dryRun=true" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# Execute (limit 200 per call to avoid overwhelming downstream)
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/bulk-replay?failureClass=TRANSIENT&limit=200" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

Repeat until `total=0`.

## Step 3: Individual replay

For PERMANENT or BUSINESS_REJECTED entries after fixing the root cause:

```bash
# Replay one outbox DLQ entry
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/outbox/789/replay" \
  -H "Authorization: Bearer $ADMIN_TOKEN"

# Replay one webhook DLQ entry
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/webhook/456/replay" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Step 4: Discard (no replay)

For entries that cannot and should not be replayed:

```bash
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/outbox/789/discard" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
curl -X POST "https://api.payments-ledger.io/api/v2/admin/dlq/webhook/456/discard" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

## Audit trail

Every DLQ replay and discard operation is gated by `hasRole('ADMIN')` and visible in the application audit log at `/api/v2/admin/audit`.

Ensure the operator's identity is logged in your authentication system (Okta, etc.) before performing bulk operations.

## DLQ depth monitoring

```bash
# Prometheus query for outbox DLQ depth
dlq_oldest_outbox_event_age_seconds

# Prometheus query for webhook DLQ depth
dlq_oldest_webhook_event_age_seconds
```

Grafana dashboard: `payments-ledger-dlq-operations`.

## Rollback after accidental replay

Replaying a DLQ entry re-queues it as a new outbox event. If replayed accidentally:
1. Monitor handler metrics — the event will be processed on the next poll cycle (30s)
2. If the handler is idempotent, no action needed
3. If the handler produced duplicate side effects, issue a compensating operation manually
4. If the downstream is idempotent (most webhook endpoints are), the replay is safe

There is no "undo replay" operation. Design downstream systems to be idempotent.
