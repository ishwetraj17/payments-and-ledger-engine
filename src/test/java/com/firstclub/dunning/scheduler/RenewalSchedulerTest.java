package com.firstclub.dunning.scheduler;

import com.firstclub.dunning.service.RenewalService;
import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link RenewalScheduler} guard conditions and delegation.
 *
 * <p>After Phase 3B the scheduler is a thin coordinator: it acquires the advisory
 * lock and delegates to {@link RenewalService#processAllDueRenewals()} which drives
 * the keyset-cursor renewal loop.  Pagination and per-item logic are tested in
 * {@code RenewalServicePhase3BTest}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RenewalScheduler — Guard conditions")
class RenewalSchedulerTest {

    @Mock private RenewalService            renewalService;
    @Mock private SchedulerLockService      schedulerLockService;
    @Mock private PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;

    @InjectMocks private RenewalScheduler scheduler;

    @Nested
    @DisplayName("Guard conditions")
    class GuardConditions {

        @Test
        @DisplayName("runRenewals_notPrimary_skipsExecution")
        void runRenewals_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.runRenewals();

            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(renewalService, never()).processAllDueRenewals();
        }

        @Test
        @DisplayName("runRenewals_lockNotAcquired_skipsExecution")
        void runRenewals_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.runRenewals();

            verify(renewalService, never()).processAllDueRenewals();
        }

        @Test
        @DisplayName("runRenewals_primaryAndLockAcquired_delegatesToProcessAllDueRenewals")
        void runRenewals_happyPath_delegatesRenewalBatch() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);

            scheduler.runRenewals();

            verify(renewalService).processAllDueRenewals();
        }
    }
}
