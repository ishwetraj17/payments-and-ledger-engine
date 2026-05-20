package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import com.firstclub.dunning.service.DunningReconciliationService.ReconciliationResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DunningReconciliationServiceTest {

    @Mock private DunningAttemptRepository      dunningAttemptRepository;
    @Mock private DunningExecutionLogRepository executionLogRepository;
    @Mock private PlatformTransactionManager    transactionManager;
    @Mock private DunningMetrics                dunningMetrics;
    @Mock private DunningAlertService           dunningAlertService;

    @InjectMocks private DunningReconciliationService reconciliationService;

    @BeforeEach
    void setUp() throws Exception {
        // TransactionTemplate calls getTransaction() before executing the callback.
        // Stubbed lenient so tests that never reach the TX path don't trigger UnnecessaryStubbingException.
        lenient().when(transactionManager.getTransaction(any()))
                .thenReturn(mock(TransactionStatus.class));
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private DunningAttempt attempt(long id, DunningStatus status) {
        DunningAttempt a = new DunningAttempt();
        a.setId(id);
        a.setStatus(status);
        a.setSubscriptionId(1L);
        a.setInvoiceId(1L);
        a.setAttemptNumber(1);
        a.setScheduledAt(LocalDateTime.now().minusHours(1));
        return a;
    }

    private DunningExecutionLog log(long id, long attemptId, ExecutionState state) {
        DunningExecutionLog l = new DunningExecutionLog();
        l.setId(id);
        l.setAttemptId(attemptId);
        l.setPiId(100L);
        l.setIdempotencyKey("dunning:v1:" + attemptId + ":100");
        l.setState(state);
        l.setUpdatedAt(LocalDateTime.now());
        return l;
    }

    // ── EmptyScan ──────────────────────────────────────────────────────────────

    @Nested
    class EmptyScan {

        @Test
        void emptyCandidate_returnsZeroResult() {
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.fixed()).isZero();
            assertThat(result.dangerous()).isZero();
            assertThat(result.skipped()).isZero();
        }
    }

    // ── No execution log found ─────────────────────────────────────────────────

    @Nested
    class NoLogScenarios {

        @Test
        void scheduled_noLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.SCHEDULED);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.fixed()).isZero();
            assertThat(result.dangerous()).isZero();
        }

        @Test
        void inProgressNoPiId_noLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            // piId null → Phase A not yet complete, no log is expected
            a.setPiId(null);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        void inProgressWithPiId_noLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            a.setPiId(42L); // piId set but log not yet written — live node between Phase A and Pre-B
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        void successAttempt_noLog_dangerous_anomalyEmitted() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.dangerous()).isEqualTo(1);
            assertThat(result.fixed()).isZero();
            verify(dunningMetrics).incrementReconciliationAnomaly(
                    DunningReconciliationService.REASON_NO_LOG_FOUND);
            verify(dunningAttemptRepository, never()).save(any());
        }

        @Test
        void failedAttempt_noLog_dangerous_anomalyEmitted() {
            DunningAttempt a = attempt(1L, DunningStatus.FAILED);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of());

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.dangerous()).isEqualTo(1);
            verify(dunningMetrics).incrementReconciliationAnomaly(
                    DunningReconciliationService.REASON_NO_LOG_FOUND);
        }
    }

    // ── Already consistent ─────────────────────────────────────────────────────

    @Nested
    class AlreadyConsistent {

        @Test
        void success_successLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
            assertThat(result.fixed()).isZero();
            verify(executionLogRepository, never()).save(any());
            verify(dunningAttemptRepository, never()).save(any());
        }

        @Test
        void failed_failedLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.FAILED);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.FAILED);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        void scheduled_withLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.SCHEDULED);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
        }

        @Test
        void inProgress_initiatedLog_skipped() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);
            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.skipped()).isEqualTo(1);
        }
    }

    // ── Type 1: attempt=SUCCESS, log=non-SUCCESS → advance log ────────────────

    @Nested
    class Type1Fix {

        @Test
        void success_initiatedLog_advancesLogToSuccess_reasonInitiated() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            DunningAttempt freshAttempt = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog freshLog = log(10L, 1L, ExecutionState.INITIATED);
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(freshAttempt));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(freshLog));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.fixed()).isEqualTo(1);
            assertThat(result.skipped()).isZero();

            ArgumentCaptor<DunningExecutionLog> captor = ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(captor.capture());
            assertThat(captor.getValue().getState()).isEqualTo(ExecutionState.SUCCESS);

            verify(dunningMetrics).incrementReconciliationFixed(
                    DunningReconciliationService.REASON_ATTEMPT_SUCCESS_LOG_INITIATED);
        }

        @Test
        void success_failedLog_advancesLogToSuccess_reasonFailed() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.FAILED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            DunningAttempt freshAttempt = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog freshLog = log(10L, 1L, ExecutionState.FAILED);
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(freshAttempt));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(freshLog));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.fixed()).isEqualTo(1);

            ArgumentCaptor<DunningExecutionLog> captor = ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(captor.capture());
            assertThat(captor.getValue().getState()).isEqualTo(ExecutionState.SUCCESS);

            verify(dunningMetrics).incrementReconciliationFixed(
                    DunningReconciliationService.REASON_ATTEMPT_SUCCESS_LOG_FAILED);
        }
    }

    // ── Type 2: attempt=FAILED, log=SUCCESS → DANGEROUS, never auto-correct ───

    @Nested
    class Type2Dangerous {

        @Test
        void failed_successLog_dangerous_noMutations() {
            DunningAttempt a = attempt(1L, DunningStatus.FAILED);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.dangerous()).isEqualTo(1);
            assertThat(result.fixed()).isZero();
            verify(dunningAttemptRepository, never()).save(any());
            verify(executionLogRepository, never()).save(any());
            verify(dunningMetrics).incrementReconciliationAnomaly(
                    DunningReconciliationService.REASON_DANGEROUS_ATTEMPT_FAILED_LOG_SUCCESS);
        }
    }

    // ── Type 3: attempt=IN_PROGRESS, log=terminal → advance attempt ───────────

    @Nested
    class Type3Fix {

        @Test
        void inProgress_successLog_advancesAttemptToSuccess_clearsLease() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            a.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(5));
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            DunningAttempt freshAttempt = attempt(1L, DunningStatus.IN_PROGRESS);
            freshAttempt.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(5));
            DunningExecutionLog freshLog = log(10L, 1L, ExecutionState.SUCCESS);
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(freshAttempt));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(freshLog));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.fixed()).isEqualTo(1);

            ArgumentCaptor<DunningAttempt> captor = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository).save(captor.capture());
            assertThat(captor.getValue().getStatus()).isEqualTo(DunningStatus.SUCCESS);
            assertThat(captor.getValue().getLeaseExpiresAt()).isNull();

            verify(dunningMetrics).incrementReconciliationFixed(
                    DunningReconciliationService.REASON_ATTEMPT_IN_PROGRESS_LOG_TERMINAL);
        }

        @Test
        void inProgress_failedLog_advancesAttemptToFailed_clearsLease() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.FAILED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));

            DunningAttempt freshAttempt = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog freshLog = log(10L, 1L, ExecutionState.FAILED);
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(freshAttempt));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(freshLog));

            ReconciliationResult result = reconciliationService.reconcile();

            assertThat(result.fixed()).isEqualTo(1);

            ArgumentCaptor<DunningAttempt> captor = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository).save(captor.capture());
            assertThat(captor.getValue().getStatus()).isEqualTo(DunningStatus.FAILED);
            assertThat(captor.getValue().getLeaseExpiresAt()).isNull();

            verify(dunningMetrics).incrementReconciliationFixed(
                    DunningReconciliationService.REASON_ATTEMPT_IN_PROGRESS_LOG_TERMINAL);
        }
    }

    // ── Reload guard: concurrent resolution between scan and fix ──────────────

    @Nested
    class ReloadGuard {

        // fixLogToMatchAttempt guards

        @Test
        void fixLog_reloadAttemptMissing_noSave() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.empty());
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.INITIATED)));

            reconciliationService.reconcile();

            verify(executionLogRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixLog_reloadLogMissing_noSave() {
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.SUCCESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.empty());

            reconciliationService.reconcile();

            verify(executionLogRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixLog_reloadAttemptNoLongerSuccess_noSave() {
            // Another node reverted or updated the attempt between scan and fix
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.IN_PROGRESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.INITIATED)));

            reconciliationService.reconcile();

            verify(executionLogRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixLog_reloadLogAlreadyTargetState_noSave() {
            // Another node already advanced the log between scan and fix
            DunningAttempt a = attempt(1L, DunningStatus.SUCCESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.INITIATED);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.SUCCESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.SUCCESS)));

            reconciliationService.reconcile();

            verify(executionLogRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        // fixAttemptToMatchLog guards

        @Test
        void fixAttempt_reloadAttemptMissing_noSave() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.empty());
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.SUCCESS)));

            reconciliationService.reconcile();

            verify(dunningAttemptRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixAttempt_reloadLogMissing_noSave() {
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.IN_PROGRESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.empty());

            reconciliationService.reconcile();

            verify(dunningAttemptRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixAttempt_reloadAttemptNoLongerInProgress_noSave() {
            // Another node already resolved the attempt between scan and fix
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.SUCCESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.SUCCESS)));

            reconciliationService.reconcile();

            verify(dunningAttemptRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }

        @Test
        void fixAttempt_reloadLogNoLongerTerminal_noSave() {
            // Log rolled back to INITIATED between scan and fix — don't apply the fix
            DunningAttempt a = attempt(1L, DunningStatus.IN_PROGRESS);
            DunningExecutionLog l = log(10L, 1L, ExecutionState.SUCCESS);

            when(dunningAttemptRepository.findRecentV1AttemptsForReconciliation(any(), anyInt()))
                    .thenReturn(List.of(a));
            when(executionLogRepository.findByAttemptId(1L)).thenReturn(List.of(l));
            when(dunningAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt(1L, DunningStatus.IN_PROGRESS)));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(log(10L, 1L, ExecutionState.INITIATED)));

            reconciliationService.reconcile();

            verify(dunningAttemptRepository, never()).save(any());
            verify(dunningMetrics, never()).incrementReconciliationFixed(any());
        }
    }
}
