package com.shwetraj.outbox.cdc;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Routes outbox aggregate types to Kafka topic names and provides a consistent
 * partition hint for per-aggregate ordering.
 *
 * <h3>Topic naming convention</h3>
 * Topics are constructed as: {@code {topicPrefix}.{topicSuffix}}
 * where the prefix defaults to {@code payments-ledger} and is configurable via
 * {@code app.outbox.cdc.topic-prefix}.
 *
 * <p>Unknown aggregate types fall through to a generic topic:
 * {@code {prefix}.events.{aggregateType.toLowerCase()}}.
 */
@Component
public class EventTopicRouter {

    /** Default number of Kafka partitions for the standard topic layout. */
    private static final int DEFAULT_PARTITION_COUNT = 12;

    private static final Map<String, String> TOPIC_MAP = Map.of(
        "Payment",      "payments.events",
        "Subscription", "subscriptions.events",
        "Invoice",      "billing.events",
        "Refund",       "payments.events",
        "Dispute",      "payments.events",
        "Merchant",     "merchants.events"
    );

    @Value("${app.outbox.cdc.topic-prefix:payments-ledger}")
    private String topicPrefix;

    /**
     * Returns the fully-qualified Kafka topic name for a given aggregate type.
     *
     * @param aggregateType the DDD aggregate type string (e.g. "Payment", "Invoice")
     * @return Kafka topic name
     */
    public String topicFor(String aggregateType) {
        if (aggregateType == null) {
            return topicPrefix + ".events.default";
        }
        String suffix = TOPIC_MAP.getOrDefault(aggregateType,
                "events." + aggregateType.toLowerCase());
        return topicPrefix + "." + suffix;
    }

    /**
     * Returns a consistent partition hint (0–11) for the given aggregate type.
     * The hint is derived from a hash of the aggregate type string so that
     * all events of the same aggregate type cluster onto the same partition
     * hint, supporting ordered delivery per aggregate type.
     *
     * <p>The Kafka producer should treat this as a hint and apply the actual
     * partition assignment based on the {@code partitionKey} (aggregate ID).
     *
     * @param aggregateType the DDD aggregate type string
     * @return partition hint in [0, DEFAULT_PARTITION_COUNT)
     */
    public int partitionHintFor(String aggregateType) {
        if (aggregateType == null) {
            return 0;
        }
        return Math.abs(aggregateType.hashCode()) % DEFAULT_PARTITION_COUNT;
    }
}
