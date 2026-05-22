package com.firstclub.dunning.scheduler;

import com.firstclub.dunning.service.DunningReconciliationService;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DunningReconciliationSchedulerTest {

    @Mock DunningReconciliationService reconciliationService;
    @Mock SchedulerLockService         schedulerLockService;
    @Mock PrimaryOnlySchedulerGuard    primaryOnlyGuard;
    @Mock SchedulerMetrics             schedulerMetrics;

    DunningReconciliationScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new DunningReconciliationScheduler(
                reconciliationService, schedulerLockService, primaryOnlyGuard, schedulerMetrics);
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(schedulerMetrics).run(any(), any());
    }

    @Test
    void skipsWhenGuardDenies() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(false);

        scheduler.runReconciliation();

        verify(schedulerMetrics).recordSkip(any());
        verify(reconciliationService, never()).reconcile();
    }

    @Test
    void skipsWhenLockNotAcquired() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

        scheduler.runReconciliation();

        verify(schedulerMetrics).recordSkip(any());
        verify(reconciliationService, never()).reconcile();
    }

    @Test
    void runsReconciliationWhenGuardAndLockPass() {
        when(primaryOnlyGuard.canRunScheduler(any())).thenReturn(true);
        when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
        when(reconciliationService.reconcile())
                .thenReturn(new DunningReconciliationService.ReconciliationResult(2, 0, 1));

        scheduler.runReconciliation();

        verify(reconciliationService).reconcile();
        verify(schedulerMetrics).run(any(), any());
    }
}
