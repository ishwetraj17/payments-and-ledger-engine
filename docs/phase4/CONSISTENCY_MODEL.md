# Consistency Model

## Overview

This system provides **read-your-writes consistency within a merchant session** and
**eventual consistency for projections and async aggregations**.

## Synchronous (strong) guarantees

| Operation | Consistency |
|-----------|-------------|
| Ledger debit/credit | Serializable — append-only ledger with DB constraints prevent double-debit |
| Payment intent state transitions | Optimistic locking (`@Version`) on `payment_intents_v2` |
| Idempotency key creation | `ON CONFLICT DO NOTHING` — exactly-once creation guaranteed at DB level |
| Outbox publication | Atomic with the business transaction — outbox event is always written or the business record is rolled back |
| Audit entry creation | Synchronous within the same transaction as the business operation |

## Eventual guarantees

| Operation | Consistency | Lag |
|-----------|-------------|-----|
| Projection updates | Eventually consistent — updated by event listeners after the producing transaction commits | Milliseconds under normal load |
| Projection rebuilds | Stale during rebuild — `X-Projection-Rebuilding: true` header signals consumers | Minutes |
| Outbox delivery to handlers | At-least-once — handlers must be idempotent | Seconds (30s poll interval) |
| Replica reads | Bounded staleness — disabled when `replay_lag > max-lag-seconds` (default 30s) | 0–30s |
| DLQ age metrics | Prometheus scrape interval | 15s |

## Read-after-write guarantees

- API operations that mutate state always read from the primary for the duration of the same HTTP request.
- `@ForcePrimary` annotation forces specific queries to the primary even in read-heavy contexts.
- The `X-Force-Primary: true` request header is not implemented; consumers needing read-after-write must retry with backoff or use explicit primary routing.

## Projection staleness signals

When a projection rebuild is active, the API returns:
```
X-Projection-Rebuilding: true
```
Consumers SHOULD treat any projection data in this response as potentially stale and either:
1. Display a "data refreshing" indicator to the user
2. Retry after a delay (recommend 60s)
3. Fall back to the authoritative ledger/event source

## Replica routing

Reads are routed to the replica when:
- `app.datasource.replica.enabled=true`
- `replay_lag <= app.datasource.replica.max-lag-seconds` (default 30s)
- `consecutiveSafeReadings >= app.datasource.replica.recovery-cycles` (default 3) — hysteresis prevents oscillation

`@ForcePrimary`-annotated methods always route to primary regardless of replica state.

## Outbox delivery model

The outbox provides an **at-least-once** delivery guarantee:
- Each event is delivered to exactly one handler per attempt.
- If a handler throws, the event is retried (up to `max-retry-count` attempts).
- After exhausting retries the event moves to `dead_letter_messages`.
- DLQ entries can be replayed manually via the Unified DLQ API.

There is **no exactly-once** guarantee at the handler boundary. Every handler must be idempotent.

## Saga consistency

Saga steps are logged to `saga_executions`/`saga_steps` in `REQUIRES_NEW` transactions.
A saga log entry is always written even if the business transaction rolls back, making
the log useful for incident diagnosis.

Saga compensations are not automated — failed sagas require operator intervention
via the saga execution log and manual replay of the failed step.
