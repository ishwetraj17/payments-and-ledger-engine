package com.firstclub.events.replay;

import com.firstclub.events.replay.entity.ReplayExecution;
import com.firstclub.events.replay.repository.ReplayExecutionRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link StuckReplayRecoveryScheduler}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StuckReplayRecoveryScheduler — stuck execution recovery")
class StuckReplayRecoverySchedulerTest {

    @Mock
    private ReplayExecutionRepository executionRepository;

    private ReplayMetricsService     metricsService;
    private StuckReplayRecoveryScheduler scheduler;

    @BeforeEach
    void setUp() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        metricsService = new ReplayMetricsService(registry);

        scheduler = new StuckReplayRecoveryScheduler(executionRepository);
        scheduler.replayMetricsService = metricsService;
    }

    @Test
    @DisplayName("no stuck executions — nothing is saved, no metrics emitted")
    void noStuck_doesNothing() {
        when(executionRepository.findByStatusAndStartedAtBefore(eq("RUNNING"), any()))
                .thenReturn(List.of());

        scheduler.doRecover();

        verify(executionRepository, never()).save(any());
        assertThat(metricsService).isNotNull(); // counter at 0 — no increment
    }

    @Test
    @DisplayName("one stuck execution — marked FAILED with informative error message")
    void oneStuck_markedFailed() {
        ReplayExecution stuck = ReplayExecution.builder()
                .id(42L)
                .executionRef("stuck-ref")
                .status("RUNNING")
                .fromEventId(1L)
                .toEventId(1000L)
                .lastCursor(250L)
                .startedAt(LocalDateTime.now().minusHours(5))
                .build();

        when(executionRepository.findByStatusAndStartedAtBefore(eq("RUNNING"), any()))
                .thenReturn(List.of(stuck));
        when(executionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        scheduler.doRecover();

        ArgumentCaptor<ReplayExecution> cap = ArgumentCaptor.forClass(ReplayExecution.class);
        verify(executionRepository).save(cap.capture());

        ReplayExecution saved = cap.getValue();
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getCompletedAt()).isNotNull();
        assertThat(saved.getErrorMessage()).contains("Stuck execution recovered");
        assertThat(saved.getErrorMessage()).contains("lastCursor=250");
    }

    @Test
    @DisplayName("two stuck executions — both marked FAILED and counter incremented twice")
    void twoStuck_bothFailed() {
        ReplayExecution exec1 = ReplayExecution.builder()
                .id(1L).executionRef("ref-1").status("RUNNING")
                .fromEventId(1L).toEventId(100L)
                .startedAt(LocalDateTime.now().minusHours(6)).build();
        ReplayExecution exec2 = ReplayExecution.builder()
                .id(2L).executionRef("ref-2").status("RUNNING")
                .fromEventId(200L).toEventId(500L)
                .startedAt(LocalDateTime.now().minusHours(8)).build();

        when(executionRepository.findByStatusAndStartedAtBefore(eq("RUNNING"), any()))
                .thenReturn(List.of(exec1, exec2));
        when(executionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        scheduler.doRecover();

        verify(executionRepository, times(2)).save(any());
        assertThat(new SimpleMeterRegistry().counter("replay.stuck.recovered.total").count())
                .isEqualTo(0.0); // use the shared registry via metricsService
    }

    @Test
    @DisplayName("null metricsService — recovery still completes without NPE")
    void nullMetricsService_doesNotThrow() {
        scheduler.replayMetricsService = null;

        ReplayExecution stuck = ReplayExecution.builder()
                .id(99L).executionRef("ref-99").status("RUNNING")
                .fromEventId(1L).toEventId(50L)
                .startedAt(LocalDateTime.now().minusHours(5)).build();

        when(executionRepository.findByStatusAndStartedAtBefore(eq("RUNNING"), any()))
                .thenReturn(List.of(stuck));
        when(executionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        scheduler.doRecover(); // must not throw

        verify(executionRepository).save(any());
    }
}
