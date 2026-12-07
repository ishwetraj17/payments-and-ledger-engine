package com.shwetraj.outbox.cdc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("EventTopicRouter — topic and partition hint routing")
class EventTopicRouterTest {

    private EventTopicRouter router;

    @BeforeEach
    void setUp() throws Exception {
        router = new EventTopicRouter();
        // Inject the default topic prefix since @Value is not processed without a Spring context
        var field = EventTopicRouter.class.getDeclaredField("topicPrefix");
        field.setAccessible(true);
        field.set(router, "payments-ledger");
    }

    @Test
    @DisplayName("testKnownAggregateType_routesToCorrectTopic")
    void testKnownAggregateType_routesToCorrectTopic() {
        assertThat(router.topicFor("Payment")).isEqualTo("payments-ledger.payments.events");
        assertThat(router.topicFor("Subscription")).isEqualTo("payments-ledger.subscriptions.events");
        assertThat(router.topicFor("Invoice")).isEqualTo("payments-ledger.billing.events");
        assertThat(router.topicFor("Refund")).isEqualTo("payments-ledger.payments.events");
        assertThat(router.topicFor("Dispute")).isEqualTo("payments-ledger.payments.events");
        assertThat(router.topicFor("Merchant")).isEqualTo("payments-ledger.merchants.events");
    }

    @Test
    @DisplayName("testUnknownAggregateType_routesToDefaultTopic")
    void testUnknownAggregateType_routesToDefaultTopic() {
        // Unknown type → generic pattern: payments-ledger.events.{type.toLowerCase()}
        assertThat(router.topicFor("OrderItem")).isEqualTo("payments-ledger.events.orderitem");
        assertThat(router.topicFor("Payout")).isEqualTo("payments-ledger.events.payout");
        assertThat(router.topicFor("Ledger")).isEqualTo("payments-ledger.events.ledger");
    }

    @Test
    @DisplayName("testNullAggregateType_routesToDefaultTopic")
    void testNullAggregateType_routesToDefaultTopic() {
        assertThat(router.topicFor(null)).isEqualTo("payments-ledger.events.default");
    }

    @ParameterizedTest(name = "aggregateType={0} → partitionHint in [0,12)")
    @CsvSource({
        "Payment",
        "Subscription",
        "Invoice",
        "Refund",
        "Merchant",
        "Unknown"
    })
    @DisplayName("partitionHint is always in [0, 12)")
    void partitionHintAlwaysInRange(String aggregateType) {
        int hint = router.partitionHintFor(aggregateType);
        assertThat(hint).isBetween(0, 11);
    }

    @Test
    @DisplayName("partitionHint for null is 0")
    void partitionHintForNull_isZero() {
        assertThat(router.partitionHintFor(null)).isZero();
    }

    @Test
    @DisplayName("partitionHint is stable (same type always produces same hint)")
    void partitionHintIsStable() {
        int first  = router.partitionHintFor("Payment");
        int second = router.partitionHintFor("Payment");
        assertThat(first).isEqualTo(second);
    }
}
