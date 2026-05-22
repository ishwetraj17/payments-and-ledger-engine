package com.firstclub.platform.health;

import com.firstclub.platform.scheduler.health.SchedulerHealth;
import com.firstclub.platform.scheduler.health.SchedulerHealthMonitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.health.Status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SchedulerStalenessHealthIndicatorTest {

    @Mock SchedulerHealthMonitor schedulerHealthMonitor;

    SchedulerStalenessHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        indicator = new SchedulerStalenessHealthIndicator(schedulerHealthMonitor);
    }

    private SchedulerHealthMonitor.SchedulerStatusSnapshot snapshot(String name, SchedulerHealth health) {
        return new SchedulerHealthMonitor.SchedulerStatusSnapshot(
                name, health,
                health == SchedulerHealth.HEALTHY ? Instant.now() : null,
                health == SchedulerHealth.NEVER_RAN ? null : Instant.now().minusSeconds(60),
                health.name(),
                Duration.ofMinutes(30));
    }

    @Test
    void health_noSnapshots_returnsUp() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of());

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_allHealthy_returnsUp() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("sched-a", SchedulerHealth.HEALTHY),
                snapshot("sched-b", SchedulerHealth.HEALTHY)));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_anyStale_returnsUnknown() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("sched-a", SchedulerHealth.HEALTHY),
                snapshot("sched-b", SchedulerHealth.STALE)));

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(health.getDetails().get("staleCount")).isEqualTo(1L);
    }

    @Test
    void health_neverRanMixedWithHealthy_returnsUnknown() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("sched-a", SchedulerHealth.HEALTHY),
                snapshot("sched-b", SchedulerHealth.NEVER_RAN)));

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(health.getDetails().get("neverRanCount")).isEqualTo(1L);
    }

    @Test
    void health_allNeverRan_returnsUp() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("sched-a", SchedulerHealth.NEVER_RAN),
                snapshot("sched-b", SchedulerHealth.NEVER_RAN)));

        // All never ran, no healthy ones → fresh deployment path
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_staleCountAndHealthyCountReflectedInDetails() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("s1", SchedulerHealth.HEALTHY),
                snapshot("s2", SchedulerHealth.STALE),
                snapshot("s3", SchedulerHealth.STALE)));

        var details = indicator.health().getDetails();

        assertThat(details.get("totalSchedulers")).isEqualTo(3);
        assertThat(details.get("staleCount")).isEqualTo(2L);
        assertThat(details.get("healthyCount")).isEqualTo(1L);
    }

    @Test
    void health_schedulerDetailsIncludedInResponse() {
        when(schedulerHealthMonitor.getAllSnapshots(any())).thenReturn(List.of(
                snapshot("outbox-poller", SchedulerHealth.HEALTHY)));

        var details = indicator.health().getDetails();

        assertThat(details).containsKey("outbox-poller");
    }
}
