package com.firstclub.platform.idempotency.scheduler;

import com.firstclub.platform.idempotency.IdempotencyMetrics;
import com.firstclub.platform.idempotency.service.IdempotencyRecordService;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import io.micrometer.core.instrument.Counter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("IdempotencyCleanupScheduler — Guard conditions")
class IdempotencyCleanupSchedulerGuardTest {

    @Mock private IdempotencyRecordService  recordService;
    @Mock private SchedulerLockService      schedulerLockService;
    @Mock private PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;
    @Mock private SchedulerMetrics          schedulerMetrics;
    @Mock private IdempotencyMetrics        idempotencyMetrics;
    @Mock private Counter                   stuckResetCounter;

    private IdempotencyCleanupScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new IdempotencyCleanupScheduler(
                recordService, schedulerLockService, primaryOnlySchedulerGuard,
                schedulerMetrics, idempotencyMetrics);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(schedulerMetrics).run(any(), any());
        when(idempotencyMetrics.getStuckResetTotal()).thenReturn(stuckResetCounter);
    }

    @Nested
    @DisplayName("Guard conditions")
    class GuardConditions {

        @Test
        @DisplayName("resetStuckProcessing_notPrimary_skipsAndReturnsZero")
        void resetStuck_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            int result = scheduler.resetStuckProcessing();

            assertThat(result).isZero();
            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(recordService, never()).resetStuckProcessing(any());
        }

        @Test
        @DisplayName("resetStuckProcessing_lockNotAcquired_skipsAndReturnsZero")
        void resetStuck_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            int result = scheduler.resetStuckProcessing();

            assertThat(result).isZero();
            verify(recordService, never()).resetStuckProcessing(any());
        }

        @Test
        @DisplayName("resetStuckProcessing_primaryAndLockAcquired_delegatesToRecordService")
        void resetStuck_happyPath_delegatesToService() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
            when(recordService.resetStuckProcessing(any())).thenReturn(3);

            int result = scheduler.resetStuckProcessing();

            assertThat(result).isEqualTo(3);
            verify(recordService).resetStuckProcessing(any(Duration.class));
        }
    }
}
