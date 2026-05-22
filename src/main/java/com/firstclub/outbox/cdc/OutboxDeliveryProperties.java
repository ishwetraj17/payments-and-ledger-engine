package com.firstclub.outbox.cdc;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for controlling dual-delivery migration from the
 * in-process outbox poller to a Kafka / Debezium CDC pipeline.
 *
 * <h3>Migration path</h3>
 * <ol>
 *   <li>Start with {@code app.outbox.delivery.mode=POLLING_ONLY} (default — safe).</li>
 *   <li>Deploy Debezium / Kafka consumer and set {@code mode=DUAL} to run both
 *       paths simultaneously. Monitor {@code outbox.delivery.mode} counters.</li>
 *   <li>Once Kafka delivery is confirmed correct, set {@code mode=KAFKA_ONLY}
 *       and disable the in-process poller.</li>
 * </ol>
 */
@ConfigurationProperties(prefix = "app.outbox.delivery")
@Component
@Data
public class OutboxDeliveryProperties {

    /**
     * Active delivery mode. Defaults to {@link OutboxDeliveryMode#POLLING_ONLY}
     * for safe operation before Kafka is deployed.
     */
    private OutboxDeliveryMode mode = OutboxDeliveryMode.POLLING_ONLY;

    /**
     * When {@code true} and {@link OutboxDeliveryMode#DUAL} is active, the
     * coordinator tracks delivery counts per event and emits dedup-skip metrics
     * when an event is delivered by both paths.
     */
    private boolean dedupOnDualMode = true;
}
