package com.firstclub.outbox.throttle;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxDispatchThrottleTest {

    SimpleMeterRegistry registry;
    OutboxDispatchThrottle throttle;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        throttle = new OutboxDispatchThrottle(registry);
        throttle.failureThreshold = 5;
        throttle.baseBackoffMs = 100; // short for tests
        throttle.maxExponent = 3;
        throttle.registerMetrics();
    }

    @Test
    void notThrottled_initially() {
        assertThat(throttle.isThrottled("PAYMENT")).isFalse();
    }

    @Test
    void belowThreshold_notThrottled() {
        throttle.recordFailure("PAYMENT");
        throttle.recordFailure("PAYMENT");
        throttle.recordFailure("PAYMENT");
        throttle.recordFailure("PAYMENT"); // 4 failures, threshold is 5

        assertThat(throttle.isThrottled("PAYMENT")).isFalse();
    }

    @Test
    void atThreshold_throttleActivates() {
        for (int i = 0; i < 5; i++) throttle.recordFailure("PAYMENT");

        assertThat(throttle.isThrottled("PAYMENT")).isTrue();
        assertThat(registry.find("outbox.throttle.applied.total").counter().count()).isEqualTo(1.0);
        assertThat(registry.find("outbox.throttle.active").gauge().value()).isEqualTo(1.0);
    }

    @Test
    void successAfterThrottle_resetsThrottle() throws InterruptedException {
        for (int i = 0; i < 5; i++) throttle.recordFailure("PAYMENT");
        assertThat(throttle.isThrottled("PAYMENT")).isTrue();

        throttle.recordSuccess("PAYMENT");

        assertThat(throttle.isThrottled("PAYMENT")).isFalse();
        assertThat(registry.find("outbox.throttle.active").gauge().value()).isEqualTo(0.0);
    }

    @Test
    void differentTypes_throttledIndependently() {
        for (int i = 0; i < 5; i++) throttle.recordFailure("PAYMENT");

        assertThat(throttle.isThrottled("PAYMENT")).isTrue();
        assertThat(throttle.isThrottled("SUBSCRIPTION")).isFalse();
    }

    @Test
    void failureCount_tracksPerType() {
        throttle.recordFailure("PAYMENT");
        throttle.recordFailure("PAYMENT");
        throttle.recordFailure("INVOICE");

        assertThat(throttle.getFailureCount("PAYMENT")).isEqualTo(2);
        assertThat(throttle.getFailureCount("INVOICE")).isEqualTo(1);
        assertThat(throttle.getFailureCount("UNKNOWN")).isEqualTo(0);
    }

    @Test
    void metricsRegistered() {
        assertThat(registry.find("outbox.throttle.applied.total").counter()).isNotNull();
        assertThat(registry.find("outbox.throttle.active").gauge()).isNotNull();
    }
}
