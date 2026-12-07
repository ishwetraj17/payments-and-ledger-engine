package com.shwetraj.platform.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("JvmPressureMetrics — derived JVM gauges")
class JvmPressureMetricsTest {

    private MeterRegistry   registry;
    private JvmPressureMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics  = new JvmPressureMetrics(registry);
        metrics.registerGauges();
    }

    @Nested
    @DisplayName("Gauge registration")
    class GaugeRegistration {

        @Test
        @DisplayName("allExpectedGaugesRegistered")
        void allGaugesRegistered() {
            assertThat(registry.find("jvm.heap.used.pct").gauge()).isNotNull();
            assertThat(registry.find("jvm.old.gen.used.pct").gauge()).isNotNull();
            assertThat(registry.find("jvm.gc.pause.recent.ms").gauge()).isNotNull();
            assertThat(registry.find("jvm.threads.active").gauge()).isNotNull();
        }
    }

    @Nested
    @DisplayName("refresh")
    class Refresh {

        @Test
        @DisplayName("heapUsedPctWithinBounds")
        void heapPctInRange() {
            metrics.refresh();

            Gauge g = registry.find("jvm.heap.used.pct").gauge();
            assertThat(g).isNotNull();
            assertThat(g.value()).isBetween(0.0, 100.0);
        }

        @Test
        @DisplayName("activeThreadsPositive")
        void activeThreadsPositive() {
            metrics.refresh();

            Gauge g = registry.find("jvm.threads.active").gauge();
            assertThat(g).isNotNull();
            assertThat(g.value()).isGreaterThan(0.0);
        }

        @Test
        @DisplayName("refreshDoesNotThrow")
        void refreshDoesNotThrow() {
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> metrics.refresh());
        }

        @Test
        @DisplayName("gcPauseDeltaIsNonNegative")
        void gcPauseDeltaNonNegative() {
            metrics.refresh();
            metrics.refresh();

            Gauge g = registry.find("jvm.gc.pause.recent.ms").gauge();
            assertThat(g).isNotNull();
            assertThat(g.value()).isGreaterThanOrEqualTo(0.0);
        }

        @Test
        @DisplayName("gcPauseSlaBreachCounterRegistered")
        void gcPauseSlaBreachCounterRegistered() {
            assertThat(registry.find("jvm.gc.pause.sla.breach.total").counter()).isNotNull();
        }

        @Test
        @DisplayName("gcPauseBelowThresholdDoesNotIncrementBreach")
        void noBreach_whenGcPauseBelowThreshold() {
            // Cumulative GC time since startup can exceed 200ms on a loaded CI runner.
            metrics.gcPauseThresholdMs = Long.MAX_VALUE;
            metrics.refresh();

            double breachCount = registry.find("jvm.gc.pause.sla.breach.total").counter().count();
            assertThat(breachCount).isEqualTo(0.0);
        }

        @Test
        @DisplayName("gcPauseAboveThresholdIncrementsBreach")
        void breach_whenThresholdSetToZero() {
            // With threshold=0 every refresh should breach
            metrics.gcPauseThresholdMs = 0;
            metrics.refresh();

            double breachCount = registry.find("jvm.gc.pause.sla.breach.total").counter().count();
            // GC delta >= 0 >= threshold(0), so breach must be >= 1
            assertThat(breachCount).isGreaterThanOrEqualTo(1.0);
        }
    }
}
