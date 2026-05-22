package com.firstclub.risk.scheduler;

import com.firstclub.platform.scheduler.PrimaryOnlySchedulerGuard;
import com.firstclub.platform.scheduler.lock.SchedulerLockService;
import com.firstclub.risk.review.ManualReviewEscalationService;
import com.firstclub.risk.scoring.RiskScoreDecayService;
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
 * Unit tests for {@link RiskMaintenanceScheduler} guard conditions and delegation.
 *
 * <p>After Phase 3B the scheduler is a thin coordinator: it acquires the advisory
 * lock and delegates to {@link RiskScoreDecayService#refreshAllInChunks()}.
 * Chunk pagination logic is tested in {@code RiskScoreDecayServicePhase3BTest}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RiskMaintenanceScheduler — Guard conditions")
class RiskMaintenanceSchedulerTest {

    @Mock private ManualReviewEscalationService escalationService;
    @Mock private RiskScoreDecayService         decayService;
    @Mock private SchedulerLockService          schedulerLockService;
    @Mock private PrimaryOnlySchedulerGuard     primaryOnlySchedulerGuard;

    @InjectMocks private RiskMaintenanceScheduler scheduler;

    @Nested
    @DisplayName("escalateOverdueReviewCases guard conditions")
    class EscalationGuards {

        @Test
        @DisplayName("escalateOverdueReviewCases_notPrimary_skipsExecution")
        void escalate_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.escalateOverdueReviewCases();

            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(escalationService, never()).escalateOverdueCases();
        }

        @Test
        @DisplayName("escalateOverdueReviewCases_lockNotAcquired_skipsExecution")
        void escalate_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.escalateOverdueReviewCases();

            verify(escalationService, never()).escalateOverdueCases();
        }

        @Test
        @DisplayName("escalateOverdueReviewCases_primaryAndLockAcquired_invokesService")
        void escalate_happyPath_invokesService() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);
            when(escalationService.escalateOverdueCases()).thenReturn(0);

            scheduler.escalateOverdueReviewCases();

            verify(escalationService).escalateOverdueCases();
        }
    }

    @Nested
    @DisplayName("refreshDecayedScores guard conditions")
    class DecayGuards {

        @Test
        @DisplayName("refreshDecayedScores_notPrimary_skipsExecution")
        void decay_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.refreshDecayedScores();

            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(decayService, never()).refreshAllInChunks();
        }

        @Test
        @DisplayName("refreshDecayedScores_lockNotAcquired_skipsExecution")
        void decay_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.refreshDecayedScores();

            verify(decayService, never()).refreshAllInChunks();
        }

        @Test
        @DisplayName("refreshDecayedScores_primaryAndLockAcquired_delegatesToRefreshAllInChunks")
        void decay_happyPath_delegatesToChunkedRefresh() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);

            scheduler.refreshDecayedScores();

            verify(decayService).refreshAllInChunks();
        }
    }
}
