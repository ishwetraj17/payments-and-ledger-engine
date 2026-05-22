package com.firstclub.platform.health;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OutboxLagHealthIndicatorTest {

    @Mock OutboxEventRepository outboxEventRepository;

    OutboxLagHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        indicator = new OutboxLagHealthIndicator(outboxEventRepository);
        when(outboxEventRepository.countByStatus(OutboxEventStatus.FAILED)).thenReturn(0L);
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(0L);
        when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(0L);
    }

    @Test
    void health_noBacklog_noFailed_returnsUp() {
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_pendingBelowDegradedThreshold_noFailed_returnsUp() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(100L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void health_anyFailedEvent_returnsUnknown() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.FAILED)).thenReturn(1L);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(health.getDetails()).containsEntry("failedCount", 1L);
    }

    @Test
    void health_pendingAtDegradedThreshold_returnsUnknown() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW))
                .thenReturn(OutboxLagHealthIndicator.DEGRADED_PENDING_THRESHOLD);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(health.getDetails().get("pendingCount"))
                .isEqualTo(OutboxLagHealthIndicator.DEGRADED_PENDING_THRESHOLD);
    }

    @Test
    void health_pendingAboveDegradedBelowDown_returnsUnknown() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(1000L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void health_pendingAtDownThreshold_returnsDown() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW))
                .thenReturn(OutboxLagHealthIndicator.DOWN_PENDING_THRESHOLD);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails().get("pendingCount"))
                .isEqualTo(OutboxLagHealthIndicator.DOWN_PENDING_THRESHOLD);
    }

    @Test
    void health_pendingAboveDownThreshold_returnsDown() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(9_999L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void health_pendingAndFailed_downTakesPrecedenceWhenPendingVeryHigh() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.FAILED)).thenReturn(5L);
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(10_000L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void health_newPlusProcesingSumsProperly() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(300L);
        when(outboxEventRepository.countByStatus(OutboxEventStatus.PROCESSING)).thenReturn(250L);
        // total = 550 ≥ DEGRADED_PENDING_THRESHOLD

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void health_up_includesPendingAndFailedDetails() {
        when(outboxEventRepository.countByStatus(OutboxEventStatus.NEW)).thenReturn(10L);

        var details = indicator.health().getDetails();

        assertThat(details).containsKey("pendingCount");
        assertThat(details).containsKey("failedCount");
    }
}
