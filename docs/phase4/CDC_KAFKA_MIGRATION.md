# CDC / Kafka Migration Guide

## Current state

The system uses **polling-only outbox delivery** (`POLLING_ONLY` mode).
The Kafka/CDC infrastructure classes are in place but not yet connected to a real Kafka broker.

## Delivery modes

Controlled by `app.outbox.delivery.mode` (see `OutboxDeliveryMode`):

| Mode | Behaviour |
|------|-----------|
| `POLLING_ONLY` | Only the in-process outbox poller delivers events (current default) |
| `KAFKA_ONLY` | Only the Kafka consumer delivers events; poller is disabled |
| `DUAL` | Both paths deliver events concurrently; handlers must be idempotent |

Changing the mode requires only a config change + rolling restart. No code deploy needed.

## Phase 1: Dual mode (shadow Kafka)

1. Stand up Debezium connector pointed at `outbox_events` table.
2. Configure Debezium outbox router with:
   - `route.by.field=aggregate_type`
   - `table.field.event.id=id`
   - `table.field.event.type=event_type`
   - `table.field.event.payload=payload`

3. Set `app.outbox.delivery.mode=DUAL` and deploy.

4. Monitor dual-delivery metrics:
   ```
   outbox.delivery.mode{mode="polling"}
   outbox.delivery.mode{mode="kafka"}
   outbox.delivery.dedup.skip.total
   ```

5. Verify Kafka consumer handler outcomes match poller handler outcomes.

## Phase 2: Kafka-only migration

After validating dual mode for at least 72 hours:

1. Set `app.outbox.delivery.mode=KAFKA_ONLY`.
2. Verify `outbox.delivery.mode{mode="polling"}` drops to 0.
3. The `OutboxPoller` and `OutboxShardedPoller` will skip all cycles.

**Rollback:** Set `app.outbox.delivery.mode=POLLING_ONLY` and restart.

## Schema evolution enforcement

`SchemaCompatibilityValidator` checks backward/forward compatibility when replaying events.

For Kafka consumers, wire schema validation into the consumer's deserializer:
```java
// In your Kafka consumer
List<String> violations = schemaCompatibilityValidator.validate(
    payload, CurrentEventClass.class);
if (!violations.isEmpty()) {
    // Route to DLQ
}
```

## Partition key guarantees

`KafkaReadyOutboxEvent.partitionKey()` returns `aggregateType + ":" + aggregateId`.
This ensures all events for the same aggregate are delivered to the same Kafka partition,
preserving ordering per aggregate.

**Exception:** Events without an `aggregateId` fall back to `aggregateType` only, which
may spread across partitions if different aggregate types share a partition.

## Topic routing

`EventTopicRouter` maps aggregate types to Kafka topics:

| Aggregate type | Topic |
|----------------|-------|
| `Subscription` | `{prefix}.subscriptions` |
| `Invoice` | `{prefix}.invoices` |
| `PaymentIntent` | `{prefix}.payments` |
| `Customer` | `{prefix}.customers` |
| `Ledger` | `{prefix}.ledger` |
| (others) | `{prefix}.events` (fallback) |

Configure `app.kafka.topic-prefix` to namespace topics per environment.

## Exactly-once illusion

There is **no true exactly-once** at the Kafka producer level in this architecture.
The system provides an **at-least-once** guarantee with deduplication at the consumer:
- The outbox poller uses SELECT FOR UPDATE SKIP LOCKED to avoid double-locking
- The `BusinessEffectDedupService` deduplicates handler effects using a fingerprint
- Kafka consumers must implement their own deduplication using `id` as the idempotency key

"Exactly-once illusion" is achieved by:
1. Idempotent handlers (same effect applied N times = same result as 1 time)
2. Event ID deduplication at the consumer side
3. The `replayed=true` flag on replay events prevents handler double-processing in many cases

## CDC operational metrics

Enable these Prometheus alerts when running Debezium:
```yaml
- alert: DebeziumConnectorDown
  expr: debezium_connector_status != 1
  for: 2m
  annotations:
    summary: Debezium connector not running

- alert: OutboxKafkaLagHigh
  expr: kafka_consumer_group_lag > 10000
  for: 5m
  annotations:
    summary: Kafka consumer lag is high — events are not being processed
```

## Rollback playbook

| Step | Action |
|------|--------|
| 1 | Set `app.outbox.delivery.mode=POLLING_ONLY` in config |
| 2 | Rolling restart application pods |
| 3 | Verify `outbox.delivery.mode{mode="polling"}` increases |
| 4 | Stop Debezium connector |
| 5 | Monitor outbox queue depth — should drain within minutes |

No database changes needed for rollback.
