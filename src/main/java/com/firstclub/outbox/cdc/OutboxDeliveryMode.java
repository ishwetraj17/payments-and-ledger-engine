package com.firstclub.outbox.cdc;

/**
 * Controls which delivery path(s) are active for outbox event processing.
 *
 * <ul>
 *   <li>{@link #POLLING_ONLY} — only the traditional in-process outbox poller is active.
 *       This is the default safe mode before Kafka is deployed.</li>
 *   <li>{@link #KAFKA_ONLY} — only the Kafka / Debezium CDC path is active.
 *       The in-process poller is suspended.</li>
 *   <li>{@link #DUAL} — both paths are active simultaneously, enabling a safe migration
 *       window. The {@link DualDeliveryCoordinator} tracks both delivery counts and
 *       can detect duplicates when {@code app.outbox.delivery.dedup-on-dual-mode=true}.</li>
 * </ul>
 */
public enum OutboxDeliveryMode {
    POLLING_ONLY,
    KAFKA_ONLY,
    DUAL
}
