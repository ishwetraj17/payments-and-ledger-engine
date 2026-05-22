package com.firstclub.membership.idempotency;

import com.firstclub.platform.idempotency.IdempotencyMetrics;
import com.firstclub.platform.idempotency.scheduler.IdempotencyCleanupScheduler;
import com.firstclub.platform.idempotency.service.IdempotencyRecordService;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import io.micrometer.core.instrument.Counter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("IdempotencyCleanupScheduler")
class IdempotencyCleanupSchedulerTest {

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
        // Execute the schedulerMetrics.run() lambda immediately
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(schedulerMetrics).run(any(), any());

        when(idempotencyMetrics.getStuckResetTotal()).thenReturn(stuckResetCounter);
    }

    @Test
    @DisplayName("resetStuckProcessing delegates to recordService and returns count")
    void resetStuck_delegatesToRecordService() {
        when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(recordService.resetStuckProcessing(any())).thenReturn(5);

        int count = scheduler.resetStuckProcessing();

        assertThat(count).isEqualTo(5);
        verify(recordService).resetStuckProcessing(any());
    }

    @Test
    @DisplayName("resetStuckProcessing uses configured threshold (minutes)")
    void resetStuck_usesConfiguredThreshold() {
        ReflectionTestUtils.setField(scheduler, "stuckThresholdMinutes", 10);
        when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(recordService.resetStuckProcessing(any())).thenReturn(0);

        scheduler.resetStuckProcessing();

        verify(recordService).resetStuckProcessing(
                argThat((Duration d) -> d.toMinutes() == 10));
    }

    @Test
    @DisplayName("Returns 0 when no stuck records found")
    void resetStuck_returnsZeroWhenNothing() {
        when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(recordService.resetStuckProcessing(any())).thenReturn(0);

        int count = scheduler.resetStuckProcessing();

        assertThat(count).isZero();
    }

    @Test
    @DisplayName("Returns 0 and skips when guard denies")
    void resetStuck_skipsWhenGuardDenies() {
        when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

        int count = scheduler.resetStuckProcessing();

        assertThat(count).isZero();
        verify(schedulerMetrics).recordSkip(any());
    }

    @Test
    @DisplayName("Returns 0 and skips when lock not acquired")
    void resetStuck_skipsWhenLockNotAcquired() {
        when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

        int count = scheduler.resetStuckProcessing();

        assertThat(count).isZero();
        verify(schedulerMetrics).recordSkip(any());
    }
}
