package com.firstclub.outbox.cdc;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Coordinates outbox event delivery across the polling and Kafka paths during
 * the migration window (see {@link OutboxDeliveryMode#DUAL}).
 *
 * <h3>Responsibilities</h3>
 * <ul>
 *   <li>Gate calls to the in-process poller via {@link #shouldPollerProcess()}.</li>
 *   <li>Gate calls to the Kafka consumer via {@link #shouldKafkaProcess()}.</li>
 *   <li>Emit separate counters for each delivery path so operators can confirm
 *       both paths are delivering during the dual-mode migration window.</li>
 *   <li>Track dedup skips when {@code dedupOnDualMode=true}.</li>
 * </ul>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code outbox.delivery.mode{mode="polling"}} — events delivered by the poller.</li>
 *   <li>{@code outbox.delivery.mode{mode="kafka"}} — events delivered by Kafka consumer.</li>
 *   <li>{@code outbox.delivery.dedup.skip.total} — duplicate deliveries suppressed.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DualDeliveryCoordinator {

    private final OutboxDeliveryProperties deliveryProperties;
    private final MeterRegistry            meterRegistry;

    private Counter pollerDeliveries;
    private Counter kafkaDeliveries;
    private Counter dedupSkips;

    @PostConstruct
    public void registerMetrics() {
        pollerDeliveries = Counter.builder("outbox.delivery.mode")
                .description("Events delivered by the in-process outbox poller")
                .tag("mode", "polling")
                .register(meterRegistry);

        kafkaDeliveries = Counter.builder("outbox.delivery.mode")
                .description("Events delivered by the Kafka / Debezium CDC consumer")
                .tag("mode", "kafka")
                .register(meterRegistry);

        dedupSkips = Counter.builder("outbox.delivery.dedup.skip.total")
                .description("Duplicate event deliveries suppressed during dual-mode migration")
                .register(meterRegistry);
    }

    /**
     * Returns {@code true} when the in-process poller should process events.
     * This is {@code false} only when the mode is {@link OutboxDeliveryMode#KAFKA_ONLY}.
     */
    public boolean shouldPollerProcess() {
        return deliveryProperties.getMode() != OutboxDeliveryMode.KAFKA_ONLY;
    }

    /**
     * Returns {@code true} when the Kafka consumer should process events.
     * This is {@code false} only when the mode is {@link OutboxDeliveryMode#POLLING_ONLY}.
     */
    public boolean shouldKafkaProcess() {
        return deliveryProperties.getMode() != OutboxDeliveryMode.POLLING_ONLY;
    }

    /** Records a successful poller delivery and increments the polling counter. */
    public void recordPollerDelivery() {
        pollerDeliveries.increment();
    }

    /** Records a successful Kafka delivery and increments the Kafka counter. */
    public void recordKafkaDelivery() {
        kafkaDeliveries.increment();
    }

    /** Records a dedup skip — an event that was suppressed to prevent double-delivery. */
    public void recordDedupSkip() {
        dedupSkips.increment();
        log.debug("[DUAL-DELIVERY] Dedup skip recorded (mode={})", deliveryProperties.getMode());
    }

    /** Returns the currently active delivery mode. */
    public OutboxDeliveryMode currentMode() {
        return deliveryProperties.getMode();
    }
}
