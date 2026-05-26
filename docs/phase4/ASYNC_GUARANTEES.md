# Async Processing Guarantees

## Handler idempotency requirements

Every outbox event handler **MUST** be idempotent. The outbox provides at-least-once delivery.

Handlers should:
1. Check if the effect has already been applied before applying it
2. Use the `idempotency_keys` table or a domain-specific unique constraint
3. Return success (not throw) if the effect is already applied

The `DedupAwareOutboxHandler` base class provides deduplication using `BusinessEffectDedupService`.

## Poison message handling

A "poison message" is an event that consistently causes its handler to throw, preventing
the delivery queue from draining.

Detection: The `PoisonMessageClassifier` classifies DLQ entries at write time:
- `TRANSIENT` — infrastructure failure (network timeout, DB connection)
- `PERMANENT` — handler bug or payload corruption
- `BUSINESS_REJECTED` — business rule violation
- `EXTERNAL_DEPENDENCY` — external service unavailable

When a message is classified `PERMANENT`, do not bulk-replay it. Fix the handler and replay individually.

## Duplicate event suppression

The `BusinessEffectDedupService` suppresses duplicate effects using a Redis/DB fingerprint:
1. Compute a fingerprint of the business effect (event type + aggregate ID + key fields)
2. Attempt to insert the fingerprint atomically (`saveAndFlush` with unique constraint)
3. If the insert fails (duplicate), skip the effect and return `DUPLICATE`

Metrics:
- `business_effect.dedup{result="redis_hit"}` — deduplicated via Redis cache
- `business_effect.dedup{result="db_duplicate"}` — deduplicated via DB constraint
- `business_effect.dedup{result="db_new"}` — new effect, processing proceeded

## Ordering assumptions

The system does **not** guarantee strict global ordering of event delivery. Ordering guarantees:
- Per-aggregate ordering: events for the same `(aggregateType, aggregateId)` are delivered
  in creation order (ID ordering) by the shard-aware poller
- Cross-aggregate ordering: not guaranteed

Out-of-order delivery tolerance:
- Handlers that update aggregate projections use optimistic locking and idempotent upserts
- A handler receiving event N+1 before N should check the current state before applying changes

## Retry storm prevention

The `OutboxDispatchThrottle` applies per-aggregate-type backoff when a type has a high failure rate.
When a type is throttled, the sharded poller skips it for that cycle, allowing other types to proceed.

The `SystemOverloadGuard` halts all batch processing when JVM heap pressure is high,
preventing retry storms from contributing to OOM conditions.

## Consumer lag protection

The `OutboxBacklogGuard` monitors outbox depth and applies adaptive multipliers:
- When backlog is deep, batch sizes increase to catch up
- When backlog is critical, the `OutboxDepthBackpressureFilter` sheds HTTP mutations to reduce
  new event production

Prometheus alerts fire when outbox depth exceeds configured thresholds.

## DLQ retention and cleanup

DLQ entries are retained indefinitely until manually replayed or discarded.
Recommended policy:
- Age alert: > 24h (configured in `observability/alerts.yml`)
- Operator review: daily scan of DLQ summary
- Auto-discard: NOT implemented — all discards require operator approval for auditability

## Outbox event retention

The `OutboxRetentionService` purges DONE events older than `app.outbox.retention.days` (default 30 days).
FAILED events are moved to `dead_letter_messages` before purge.

Configure retention per-environment:
- `prod`: 30 days
- `staging`: 7 days
- `local/dev`: 1 day
