package com.firstclub.platform.health;

import com.firstclub.payments.repository.DeadLetterMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.actuate.health.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DlqDepthHealthIndicatorTest {

    @Mock DeadLetterMessageRepository deadLetterMessageRepository;

    DlqDepthHealthIndicator indicator;

    @BeforeEach
    void setUp() {
        indicator = new DlqDepthHealthIndicator(deadLetterMessageRepository);
    }

    @Test
    void health_emptyDlq_returnsUp() {
        when(deadLetterMessageRepository.count()).thenReturn(0L);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("dlqDepth", 0L);
    }

    @Test
    void health_oneEntry_returnsUnknown() {
        when(deadLetterMessageRepository.count()).thenReturn(1L);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(health.getDetails()).containsEntry("dlqDepth", 1L);
    }

    @Test
    void health_49Entries_returnsUnknown() {
        when(deadLetterMessageRepository.count()).thenReturn(49L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void health_atDownThreshold_returnsDown() {
        when(deadLetterMessageRepository.count()).thenReturn(DlqDepthHealthIndicator.DOWN_THRESHOLD);

        var health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("dlqDepth", DlqDepthHealthIndicator.DOWN_THRESHOLD);
    }

    @Test
    void health_aboveDownThreshold_returnsDown() {
        when(deadLetterMessageRepository.count()).thenReturn(200L);

        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void health_down_includesImmediateActionMessage() {
        when(deadLetterMessageRepository.count()).thenReturn(100L);

        String message = (String) indicator.health().getDetails().get("message");

        assertThat(message).containsIgnoringCase("immediate");
    }
}
