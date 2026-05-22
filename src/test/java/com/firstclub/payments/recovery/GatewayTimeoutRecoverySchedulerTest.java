package com.firstclub.payments.recovery;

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
 * Unit tests for {@link GatewayTimeoutRecoveryScheduler}.
 *
 * <p>After Phase 3B the scheduler is a thin coordinator: it acquires the advisory
 * lock and immediately delegates to {@link PaymentOutcomeReconciler#recoverAll}.
 * Tests verify guard conditions and delegation — per-attempt reconcile logic is
 * tested in {@link PaymentOutcomeReconcilerTest}.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("GatewayTimeoutRecoveryScheduler — Unit Tests")
class GatewayTimeoutRecoverySchedulerTest {

    @Mock private PaymentOutcomeReconciler  paymentOutcomeReconciler;
    @Mock private SchedulerLockService      schedulerLockService;
    @Mock private PrimaryOnlySchedulerGuard primaryOnlySchedulerGuard;

    @InjectMocks
    private GatewayTimeoutRecoveryScheduler scheduler;

    @Nested
    @DisplayName("Guard conditions")
    class GuardConditions {

        @Test
        @DisplayName("recoverTimeoutAttempts_notPrimaryNode_skipsExecution")
        void recoverTimeoutAttempts_notPrimary_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(false);

            scheduler.recoverTimeoutAttempts();

            verify(schedulerLockService, never()).tryAcquireForBatch(any());
            verify(paymentOutcomeReconciler, never()).recoverAll(any());
        }

        @Test
        @DisplayName("recoverTimeoutAttempts_cannotAcquireLock_skipsExecution")
        void recoverTimeoutAttempts_lockNotAcquired_skips() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(false);

            scheduler.recoverTimeoutAttempts();

            verify(paymentOutcomeReconciler, never()).recoverAll(any());
        }
    }

    @Nested
    @DisplayName("Delegation")
    class Delegation {

        @Test
        @DisplayName("recoverTimeoutAttempts_primaryAndLockAcquired_delegatesToRecoverAll")
        void recoverTimeoutAttempts_happyPath_delegatesToRecoverAll() {
            when(primaryOnlySchedulerGuard.canRunScheduler(any())).thenReturn(true);
            when(schedulerLockService.tryAcquireForBatch(any())).thenReturn(true);

            scheduler.recoverTimeoutAttempts();

            verify(paymentOutcomeReconciler).recoverAll(any());
        }
    }
}
