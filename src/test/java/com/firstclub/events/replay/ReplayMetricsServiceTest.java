package com.firstclub.events.replay;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link ReplayMetricsService} counter and gauge registration.
 */
@DisplayName("ReplayMetricsService — counter and gauge verification")
class ReplayMetricsServiceTest {

    private SimpleMeterRegistry registry;
    private ReplayMetricsService metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics  = new ReplayMetricsService(registry);
    }

    @Test
    @DisplayName("recordStarted increments replay.started.total and replay.active gauge")
    void recordStarted_incrementsCounterAndGauge() {
        metrics.recordStarted();

        assertThat(registry.counter("replay.started.total").count()).isEqualTo(1.0);
        Gauge active = registry.find("replay.active").gauge();
        assertThat(active).isNotNull();
        assertThat(active.value()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordCompleted DONE decrements active gauge and increments DONE counter")
    void recordCompleted_done_decrementsActive() {
        metrics.recordStarted();
        metrics.recordCompleted("DONE");

        double activeVal = registry.find("replay.active").gauge().value();
        assertThat(activeVal).isEqualTo(0.0);

        Counter doneCounter = registry.find("replay.completed.total").tag("status", "DONE").counter();
        assertThat(doneCounter).isNotNull();
        assertThat(doneCounter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordCompleted FAILED increments FAILED counter")
    void recordCompleted_failed_incrementsFailedCounter() {
        metrics.recordStarted();
        metrics.recordCompleted("FAILED");

        Counter failedCounter = registry.find("replay.completed.total").tag("status", "FAILED").counter();
        assertThat(failedCounter).isNotNull();
        assertThat(failedCounter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordCompleted CANCELLED increments CANCELLED counter")
    void recordCompleted_cancelled_incrementsCancelledCounter() {
        metrics.recordStarted();
        metrics.recordCompleted("CANCELLED");

        Counter cancelledCounter = registry.find("replay.completed.total").tag("status", "CANCELLED").counter();
        assertThat(cancelledCounter).isNotNull();
        assertThat(cancelledCounter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordCompleted unknown status falls through to FAILED counter")
    void recordCompleted_unknownStatus_countsAsFailed() {
        metrics.recordStarted();
        metrics.recordCompleted("UNKNOWN_FUTURE_STATE");

        Counter failedCounter = registry.find("replay.completed.total").tag("status", "FAILED").counter();
        assertThat(failedCounter.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordEventOutcome REPLAYED increments replay.events.total{outcome=REPLAYED}")
    void recordEventOutcome_replayed() {
        metrics.recordEventOutcome("REPLAYED");

        Counter c = registry.find("replay.events.total").tag("outcome", "REPLAYED").counter();
        assertThat(c).isNotNull();
        assertThat(c.count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("recordEventOutcome covers all four outcome tags")
    void recordEventOutcome_allOutcomes() {
        metrics.recordEventOutcome("REPLAYED");
        metrics.recordEventOutcome("BLOCKED");
        metrics.recordEventOutcome("FAILED");
        metrics.recordEventOutcome("DRY_RUN");

        for (String outcome : new String[]{"REPLAYED", "BLOCKED", "FAILED", "DRY_RUN"}) {
            Counter c = registry.find("replay.events.total").tag("outcome", outcome).counter();
            assertThat(c).as("counter for outcome=%s", outcome).isNotNull();
            assertThat(c.count()).as("count for outcome=%s", outcome).isEqualTo(1.0);
        }
    }

    @Test
    @DisplayName("recordStuckRecovered increments replay.stuck.recovered.total")
    void recordStuckRecovered_incrementsCounter() {
        metrics.recordStuckRecovered();
        metrics.recordStuckRecovered();

        Counter c = registry.counter("replay.stuck.recovered.total");
        assertThat(c.count()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("active gauge reflects concurrent start/complete pairs correctly")
    void activeGauge_multipleStartComplete() {
        metrics.recordStarted();
        metrics.recordStarted();
        metrics.recordStarted();

        assertThat(registry.find("replay.active").gauge().value()).isEqualTo(3.0);

        metrics.recordCompleted("DONE");
        assertThat(registry.find("replay.active").gauge().value()).isEqualTo(2.0);

        metrics.recordCompleted("FAILED");
        metrics.recordCompleted("CANCELLED");
        assertThat(registry.find("replay.active").gauge().value()).isEqualTo(0.0);
    }
}
