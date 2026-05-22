package com.firstclub.recon.scheduler;

import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.SchedulerMetrics;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import com.firstclub.recon.service.ReconciliationService;
import com.firstclub.recon.service.SettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("NightlyReconScheduler — Guard conditions")
class NightlyReconSchedulerTest {

    @Mock private SettlementService settlementService;
    @Mock private ReconciliationService reconciliationService;
    @Mock private SchedulerLockService schedulerLockService;
    @Mock private PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;
    @Mock private SchedulerMetrics schedulerMetrics;

    NightlyReconScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new NightlyReconScheduler(
                settlementService, reconciliationService,
                schedulerLockService, primaryOnlySchedulerGuard, schedulerMetrics);
        doAnswer(inv -> { ((Runnable) inv.getArgument(1)).run(); return null; })
                .when(schedulerMetrics).run(any(), any());
    }

    @Nested
    @DisplayName("runSettlement guard conditions")
    class SettlementGuards {

        @Test
        @DisplayName("runSettlement_notPrimary_skipsExecution")
        void runSettlement_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.runSettlement();

            verify(schedulerMetrics).recordSkip(any());
            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(settlementService, never()).settleForDate(any());
        }

        @Test
        @DisplayName("runSettlement_lockNotAcquired_skipsExecution")
        void runSettlement_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.runSettlement();

            verify(schedulerMetrics).recordSkip(any());
            verify(settlementService, never()).settleForDate(any());
        }

        @Test
        @DisplayName("runSettlement_primaryAndLockAcquired_invokesService")
        void runSettlement_happyPath_invokesService() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);

            scheduler.runSettlement();

            verify(settlementService).settleForDate(any(LocalDate.class));
            verify(schedulerMetrics).run(any(), any());
        }
    }

    @Nested
    @DisplayName("runReconciliation guard conditions")
    class ReconciliationGuards {

        @Test
        @DisplayName("runReconciliation_notPrimary_skipsExecution")
        void runReconciliation_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.runReconciliation();

            verify(schedulerMetrics).recordSkip(any());
            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(reconciliationService, never()).runForDate(any());
        }

        @Test
        @DisplayName("runReconciliation_lockNotAcquired_skipsExecution")
        void runReconciliation_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.runReconciliation();

            verify(schedulerMetrics).recordSkip(any());
            verify(reconciliationService, never()).runForDate(any());
        }

        @Test
        @DisplayName("runReconciliation_primaryAndLockAcquired_invokesService")
        void runReconciliation_happyPath_invokesService() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);

            scheduler.runReconciliation();

            verify(reconciliationService).runForDate(any(LocalDate.class));
            verify(schedulerMetrics).run(any(), any());
        }
    }
}
