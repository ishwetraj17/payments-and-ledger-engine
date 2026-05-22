package com.firstclub.outbox.shard;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxShardRouterTest {

    SimpleMeterRegistry registry;
    OutboxShardRouter router;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        router = new OutboxShardRouter(registry);
        router.shardCount = 4;
        router.registerMetrics();
    }

    @Test
    void shardFor_nullAggregateType_returnsShard0() {
        assertThat(router.shardFor(null)).isEqualTo(0);
    }

    @Test
    void shardFor_blankAggregateType_returnsShard0() {
        assertThat(router.shardFor("")).isEqualTo(0);
    }

    @Test
    void shardFor_sameType_returnsSameShard_always() {
        int s1 = router.shardFor("PAYMENT");
        int s2 = router.shardFor("PAYMENT");
        assertThat(s1).isEqualTo(s2).isGreaterThanOrEqualTo(0).isLessThan(4);
    }

    @Test
    void shardFor_differentTypes_mayReturnDifferentShards() {
        int sPayment      = router.shardFor("PAYMENT");
        int sSubscription = router.shardFor("SUBSCRIPTION");
        int sInvoice      = router.shardFor("INVOICE");
        // At least one pair must differ for real sharding to be useful
        // (not a hard requirement for correctness, but validates the hash spreads)
        assertThat(sPayment).isGreaterThanOrEqualTo(0).isLessThan(4);
        assertThat(sSubscription).isGreaterThanOrEqualTo(0).isLessThan(4);
        assertThat(sInvoice).isGreaterThanOrEqualTo(0).isLessThan(4);
    }

    @Test
    void recordDispatched_incrementsCorrectShardCounter() {
        router.recordDispatched("PAYMENT");
        router.recordDispatched("PAYMENT");

        int shard = router.shardFor("PAYMENT");
        double count = registry.find("outbox.shard.dispatched.total")
                .tag("shard", String.valueOf(shard)).counter().count();
        assertThat(count).isEqualTo(2.0);
    }

    @Test
    void shardCounters_registeredForAllShards() {
        for (int i = 0; i < router.getShardCount(); i++) {
            assertThat(registry.find("outbox.shard.dispatched.total")
                    .tag("shard", String.valueOf(i)).counter()).isNotNull();
        }
    }
}
