package com.firstclub.platform.overload;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SystemOverloadGuardTest {

    SimpleMeterRegistry registry;
    SystemOverloadGuard guard;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        guard = new SystemOverloadGuard(registry);
        guard.heapThresholdPercent = 85;
        guard.heapClearPercent     = 75;
        guard.registerMetrics();
    }

    @Test
    void notOverloaded_initially() {
        assertThat(guard.isOverloaded()).isFalse();
        assertThat(guard.shouldRunBatchWork()).isTrue();
    }

    @Test
    void refresh_doesNotThrow() {
        guard.refresh();
        assertThat(guard.currentHeapUsedPercent()).isGreaterThanOrEqualTo(0);
    }

    @Test
    void metricsRegistered() {
        assertThat(registry.find("system.overload.active").gauge()).isNotNull();
        assertThat(registry.find("system.heap.used.percent").gauge()).isNotNull();
        assertThat(registry.find("system.overload.activation.total").counter()).isNotNull();
    }

    @Test
    void overloadGauge_reflectsState() {
        assertThat(registry.find("system.overload.active").gauge().value()).isEqualTo(0.0);
    }

    @Test
    void shouldRunBatchWork_invertsIsOverloaded() {
        assertThat(guard.shouldRunBatchWork()).isEqualTo(!guard.isOverloaded());
    }
}
