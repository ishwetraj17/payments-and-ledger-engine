package com.firstclub.outbox.throttle;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OutboxBacklogGuardTest {

    @Mock OutboxEventRepository outboxEventRepository;

    SimpleMeterRegistry registry;
    OutboxBacklogGuard  guard;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        guard = new OutboxBacklogGuard(outboxEventRepository, registry);
        guard.warnAgeMinutes     = 5;
        guard.criticalAgeMinutes = 15;
        guard.registerMetrics();
        // Default: empty queue
        when(outboxEventRepository.findOldestCreatedAtInStatuses(
                eq(List.of(OutboxEventStatus.NEW, OutboxEventStatus.PROCESSING))))
                .thenReturn(Optional.empty());
    }

    @Test
    void metricsRegistered() {
        assertThat(registry.find("outbox.backlog.age.seconds").gauge()).isNotNull();
        assertThat(registry.find("outbox.backlog.pressure.level").gauge()).isNotNull();
    }

    @Test
    void refresh_emptyQueue_normalPressure() {
        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(0);
        assertThat(guard.adaptiveBatchMultiplier()).isEqualTo(OutboxBacklogGuard.MULTIPLIER_NORMAL);
        assertThat(guard.currentBacklogAgeSeconds()).isEqualTo(0);
    }

    @Test
    void refresh_freshEvents_normalPressure() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(2)));

        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(0);
        assertThat(guard.adaptiveBatchMultiplier()).isEqualTo(OutboxBacklogGuard.MULTIPLIER_NORMAL);
    }

    @Test
    void refresh_warnThresholdExceeded_elevatedPressure() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(7)));

        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(1);
        assertThat(guard.adaptiveBatchMultiplier()).isEqualTo(OutboxBacklogGuard.MULTIPLIER_ELEVATED);
    }

    @Test
    void refresh_criticalThresholdExceeded_criticalPressure() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(20)));

        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(2);
        assertThat(guard.adaptiveBatchMultiplier()).isEqualTo(OutboxBacklogGuard.MULTIPLIER_CRITICAL);
    }

    @Test
    void refresh_exactlyAtWarnBoundary_normalPressure() {
        // At exactly 5 minutes, should still be NORMAL (> warn, not >=)
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(5)));

        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(0);
    }

    @Test
    void refresh_justAboveWarnBoundary_elevatedPressure() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(5).minusSeconds(1)));

        guard.refresh();

        assertThat(guard.currentPressureLevel()).isEqualTo(1);
    }

    @Test
    void backlogAgeGauge_reflectsCurrentAge() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(10)));

        guard.refresh();

        long ageSeconds = guard.currentBacklogAgeSeconds();
        assertThat(ageSeconds).isGreaterThan(9 * 60L).isLessThan(11 * 60L);
        assertThat(registry.find("outbox.backlog.age.seconds").gauge().value())
                .isGreaterThan(9 * 60.0);
    }

    @Test
    void pressureLevelGauge_reflectsCurrentLevel() {
        when(outboxEventRepository.findOldestCreatedAtInStatuses(any()))
                .thenReturn(Optional.of(LocalDateTime.now().minusMinutes(20)));

        guard.refresh();

        assertThat(registry.find("outbox.backlog.pressure.level").gauge().value()).isEqualTo(2.0);
    }

    @Test
    void multiplierConstants_correctValues() {
        assertThat(OutboxBacklogGuard.MULTIPLIER_NORMAL).isEqualTo(1);
        assertThat(OutboxBacklogGuard.MULTIPLIER_ELEVATED).isEqualTo(2);
        assertThat(OutboxBacklogGuard.MULTIPLIER_CRITICAL).isEqualTo(4);
    }
}
