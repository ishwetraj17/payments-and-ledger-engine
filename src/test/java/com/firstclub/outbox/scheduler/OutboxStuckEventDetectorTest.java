package com.firstclub.outbox.scheduler;

import com.firstclub.outbox.entity.OutboxEvent.OutboxEventStatus;
import com.firstclub.outbox.repository.OutboxEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("OutboxStuckEventDetector Unit Tests")
class OutboxStuckEventDetectorTest {

    @Mock private OutboxEventRepository outboxEventRepository;

    private SimpleMeterRegistry meterRegistry;
    private OutboxStuckEventDetector detector;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        detector = new OutboxStuckEventDetector(outboxEventRepository, meterRegistry);
        detector.registerGauges();
    }

    // ─── Gauge registration ──────────────────────────────────────────────────

    @Nested
    @DisplayName("Gauge registration")
    class GaugeRegistration {

        @Test
        @DisplayName("registers outbox.stuck.age.seconds gauge")
        void registersAgeGauge() {
            assertThat(meterRegistry.find("outbox.stuck.age.seconds").gauge()).isNotNull();
        }

        @Test
        @DisplayName("registers outbox.stuck.count gauge")
        void registersCountGauge() {
            assertThat(meterRegistry.find("outbox.stuck.count").gauge()).isNotNull();
        }

        @Test
        @DisplayName("gauges start at zero")
        void gaugesStartAtZero() {
            assertThat(meterRegistry.get("outbox.stuck.age.seconds").gauge().value()).isZero();
            assertThat(meterRegistry.get("outbox.stuck.count").gauge().value()).isZero();
        }
    }

    // ─── Normal sweep — queue empty ──────────────────────────────────────────

    @Nested
    @DisplayName("Queue empty")
    class EmptyQueue {

        @BeforeEach
        void noEvents() {
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.empty());
            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(0L);
        }

        @Test
        @DisplayName("age stays at 0 when no NEW events exist")
        void ageIsZeroWhenEmpty() {
            detector.detectStuckEvents();
            assertThat(meterRegistry.get("outbox.stuck.age.seconds").gauge().value()).isZero();
        }

        @Test
        @DisplayName("count stays at 0 when no stuck events")
        void countIsZeroWhenEmpty() {
            detector.detectStuckEvents();
            assertThat(meterRegistry.get("outbox.stuck.count").gauge().value()).isZero();
        }
    }

    // ─── Normal sweep — recent events (below threshold) ──────────────────────

    @Nested
    @DisplayName("Recent events")
    class RecentEvents {

        @Test
        @DisplayName("age gauge reflects oldest NEW event age when below threshold")
        void ageGaugeReflectsOldestEvent() {
            LocalDateTime recentTime = LocalDateTime.now().minusSeconds(30);
            when(outboxEventRepository.findOldestCreatedAtInStatuses(List.of(OutboxEventStatus.NEW)))
                    .thenReturn(Optional.of(recentTime));
            when(outboxEventRepository.countStuckEvents(eq(OutboxEventStatus.NEW), any()))
                    .thenReturn(0L);

            detector.detectStuckEvents();

            double ageSeconds = meterRegistry.get("outbox.stuck.age.seconds").gauge().value();
            assertThat(ageSeconds).isBetween(25.0, 60.0);
        }

        @Test
        @DisplayName("count gauge reflects stuck count from repository")
        void countGaugeReflectsRepository() {
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.empty());
            when(outboxEventRepository.countStuckEvents(eq(OutboxEventStatus.NEW), any()))
                    .thenReturn(5L);

            detector.detectStuckEvents();

            assertThat(meterRegistry.get("outbox.stuck.count").gauge().value()).isEqualTo(5.0);
        }
    }

    // ─── Stuck events ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Stuck events")
    class StuckEvents {

        @Test
        @DisplayName("age exceeding threshold is reported correctly")
        void ageExceedsThreshold() {
            LocalDateTime veryOldTime = LocalDateTime.now()
                    .minusMinutes(OutboxStuckEventDetector.STUCK_THRESHOLD_MINUTES + 5);
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.of(veryOldTime));
            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(1L);

            detector.detectStuckEvents();

            long thresholdSeconds = OutboxStuckEventDetector.STUCK_THRESHOLD_MINUTES * 60L;
            assertThat(meterRegistry.get("outbox.stuck.age.seconds").gauge().value())
                    .isGreaterThan(thresholdSeconds);
        }

        @Test
        @DisplayName("count gauge is updated on subsequent runs")
        void countUpdatesOnSubsequentRuns() {
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.empty());
            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(3L);
            detector.detectStuckEvents();

            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(0L);
            detector.detectStuckEvents();

            assertThat(meterRegistry.get("outbox.stuck.count").gauge().value()).isZero();
        }
    }

    // ─── Repository interactions ─────────────────────────────────────────────

    @Nested
    @DisplayName("Repository interactions")
    class RepositoryInteractions {

        @Test
        @DisplayName("queries only NEW status for oldest event")
        void queriesNewStatusOnly() {
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.empty());
            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(0L);

            detector.detectStuckEvents();

            verify(outboxEventRepository).findOldestCreatedAtInStatuses(List.of(OutboxEventStatus.NEW));
        }

        @Test
        @DisplayName("countStuckEvents is called with NEW status and past threshold time")
        void countCalledWithCorrectArgs() {
            when(outboxEventRepository.findOldestCreatedAtInStatuses(anyList()))
                    .thenReturn(Optional.empty());
            when(outboxEventRepository.countStuckEvents(any(), any())).thenReturn(0L);

            detector.detectStuckEvents();

            verify(outboxEventRepository).countStuckEvents(
                    eq(OutboxEventStatus.NEW),
                    argThat(t -> t.isBefore(LocalDateTime.now())));
        }
    }
}
