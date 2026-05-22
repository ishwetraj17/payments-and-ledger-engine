package com.firstclub.platform.health;

import com.firstclub.reporting.projections.dto.ProjectionLagReport;
import com.firstclub.reporting.projections.service.ProjectionLagMonitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.health.Status;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ProjectionLagHealthIndicatorTest {

    @Mock ProjectionLagMonitor projectionLagMonitor;

    ProjectionLagHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        indicator = new ProjectionLagHealthIndicator(projectionLagMonitor);
    }

    private ProjectionLagReport lagReport(long lagSeconds) {
        return ProjectionLagReport.builder().lagSeconds(lagSeconds).build();
    }

    @Test
    void health_noProjections_returnsUp() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of());

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails().get("maxLagSeconds")).isEqualTo(0L);
    }

    @Test
    void health_allLagsNegativeOne_treatedAsEmpty_returnsUp() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "subscription_summary", lagReport(-1L)));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_lagBelowDegradedThreshold_returnsUp() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "payment_summary", lagReport(60L)));

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails().get("maxLagSeconds")).isEqualTo(60L);
    }

    @Test
    void health_lagAtDegradedThreshold_returnsUnknown() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "payment_summary", lagReport(ProjectionLagHealthIndicator.DEGRADED_LAG_SECONDS)));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void health_lagAboveDegradedBelowDown_returnsUnknown() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "invoice_summary", lagReport(1800L)));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void health_lagAtDownThreshold_returnsDown() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "invoice_summary", lagReport(ProjectionLagHealthIndicator.DOWN_LAG_SECONDS)));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void health_maxLagDeterminesStatus_worstProjectionWins() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "proj_a", lagReport(10L),
                "proj_b", lagReport(7200L),
                "proj_c", lagReport(30L)));

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("maxLagSeconds")).isEqualTo(7200L);
    }

    @Test
    void health_mixedNegativeAndPositiveLags_negativesIgnored() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "proj_fresh",  lagReport(-1L),
                "proj_ok",     lagReport(100L)));

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails().get("maxLagSeconds")).isEqualTo(100L);
    }

    @Test
    void health_lagDetails_includedInResponse() {
        when(projectionLagMonitor.checkAllProjections()).thenReturn(Map.of(
                "subscription_summary", lagReport(120L)));

        var details = indicator.health().getDetails();

        assertThat(details).containsKey("subscription_summary");
    }
}
