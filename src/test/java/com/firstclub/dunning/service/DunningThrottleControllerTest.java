package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DunningThrottleControllerTest {

    @Mock DunningGatewayCircuitBreaker circuitBreaker;
    @Mock DunningAttemptRepository     dunningAttemptRepository;

    DunningThrottleController controller;

    @BeforeEach
    void setUp() {
        controller = new DunningThrottleController(circuitBreaker, dunningAttemptRepository);
        when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.CLOSED);
        when(dunningAttemptRepository.countByStatus(DunningStatus.SCHEDULED)).thenReturn(0L);
    }

    @Test
    void failureRate_zeroWhenNoOutcomes() {
        assertThat(controller.recentFailureRate()).isEqualTo(0.0);
    }

    @Test
    void failureRate_calculatedFromWindow() {
        // 3 successes, 2 failures → 40% failure rate
        controller.recordGatewayOutcome(true);
        controller.recordGatewayOutcome(true);
        controller.recordGatewayOutcome(true);
        controller.recordGatewayOutcome(false);
        controller.recordGatewayOutcome(false);

        assertThat(controller.recentFailureRate()).isEqualTo(0.4);
    }

    @Test
    void slidingWindow_boundedAtSampleWindow() {
        // Record SAMPLE_WINDOW + 10 outcomes, all success except the very last one
        for (int i = 0; i < DunningThrottleController.SAMPLE_WINDOW + 10; i++) {
            controller.recordGatewayOutcome(true);
        }
        controller.recordGatewayOutcome(false);

        // Window is bounded at SAMPLE_WINDOW, so the oldest entries are evicted
        // After SAMPLE_WINDOW+11 total entries, only SAMPLE_WINDOW remain
        // The 1 failure is in the window, but many successes also are
        assertThat(controller.recentFailureRate()).isLessThan(1.0);
        assertThat(controller.recentFailureRate()).isGreaterThan(0.0);
    }

    @Test
    void mode_normal_whenNoSignals() {
        assertThat(controller.currentMode()).isEqualTo(DunningOperationalMode.NORMAL);
    }

    @Test
    void mode_safe_whenHighFailureRate() {
        // 80% failure rate (above 70% threshold)
        for (int i = 0; i < 4; i++) controller.recordGatewayOutcome(false);
        controller.recordGatewayOutcome(true);

        assertThat(controller.currentMode()).isEqualTo(DunningOperationalMode.SAFE);
    }

    @Test
    void mode_throttled_whenModerateFailureRate() {
        // 50% failure rate (≥40% but <70%)
        controller.recordGatewayOutcome(false);
        controller.recordGatewayOutcome(true);

        assertThat(controller.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
    }

    @Test
    void mode_throttled_whenCircuitBreakerOpen() {
        when(circuitBreaker.getState(anyString())).thenReturn(CircuitBreaker.State.OPEN);

        assertThat(controller.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
    }

    @Test
    void mode_throttled_whenQueueDepthExceedsThreshold() {
        when(dunningAttemptRepository.countByStatus(DunningStatus.SCHEDULED))
                .thenReturn(DunningThrottleController.QUEUE_DEPTH_THROTTLE_THRESHOLD + 1);

        assertThat(controller.currentMode()).isEqualTo(DunningOperationalMode.THROTTLED);
    }

    @Test
    void effectiveBatchSize_delegatesToMode() {
        assertThat(controller.effectiveBatchSize(DunningOperationalMode.NORMAL)).isEqualTo(100);
        assertThat(controller.effectiveBatchSize(DunningOperationalMode.THROTTLED)).isEqualTo(25);
        assertThat(controller.effectiveBatchSize(DunningOperationalMode.SAFE)).isEqualTo(10);
    }
}
