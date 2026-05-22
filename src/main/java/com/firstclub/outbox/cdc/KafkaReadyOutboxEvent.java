package com.firstclub.outbox.cdc;

import com.firstclub.outbox.entity.OutboxEvent;

import java.time.LocalDateTime;

/**
 * Debezium-ready event envelope that wraps an {@link OutboxEvent} with computed
 * Kafka routing metadata.
 *
 * <p>This record is the canonical representation of an outbox event prepared
 * for Kafka dispatch — whether via the polling outbox pattern or Debezium CDC.
 * It is intentionally immutable (Java record) and contains no JPA annotations.
 *
 * <h3>Routing semantics</h3>
 * <ul>
 *   <li>{@link #topic()} — fully-qualified Kafka topic name computed from the
 *       aggregate type by {@link EventTopicRouter}.</li>
 *   <li>{@link #partitionKey()} — the aggregate ID, used as the Kafka message key
 *       to guarantee per-aggregate ordering.</li>
 *   <li>{@link #partitionHint()} — shard index hint derived from the aggregate type
 *       (0–11 for the standard 12-partition layout).</li>
 * </ul>
 */
public record KafkaReadyOutboxEvent(
        Long            id,
        String          topic,
        String          partitionKey,
        int             partitionHint,
        String          eventType,
        String          aggregateType,
        String          aggregateId,
        Long            aggregateSequence,
        String          correlationId,
        String          causationId,
        Long            merchantId,
        int             schemaVersion,
        String          payload,
        LocalDateTime   createdAt
) {

    /**
     * Creates a {@link KafkaReadyOutboxEvent} from a persisted {@link OutboxEvent}
     * by computing the Kafka topic and partition hint via the supplied router.
     *
     * @param event  the source outbox event
     * @param router the topic router used to derive topic and partition hint
     * @return a fully-populated Kafka-ready envelope
     */
    public static KafkaReadyOutboxEvent from(OutboxEvent event, EventTopicRouter router) {
        return new KafkaReadyOutboxEvent(
                event.getId(),
                router.topicFor(event.getAggregateType()),
                event.getAggregateId(),
                router.partitionHintFor(event.getAggregateType()),
                event.getEventType(),
                event.getAggregateType(),
                event.getAggregateId(),
                event.getAggregateSequence(),
                event.getCorrelationId(),
                event.getCausationId(),
                event.getMerchantId(),
                event.getSchemaVersion(),
                event.getPayload(),
                event.getCreatedAt()
        );
    }
}
