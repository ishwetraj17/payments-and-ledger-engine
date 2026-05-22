package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("DunningRecoveryService Unit Tests")
class DunningRecoveryServiceTest {

    @Mock private DunningAttemptRepository      dunningAttemptRepository;
    @Mock private DunningExecutionLogRepository executionLogRepository;
    @Mock private PlatformTransactionManager    transactionManager;
    @Mock private DunningMetrics                dunningMetrics;

    @InjectMocks
    private DunningRecoveryService recoveryService;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any()))
                .thenReturn(mock(TransactionStatus.class));
        lenient().when(executionLogRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dunningAttemptRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        // P4: lease-expired recovery path — default to empty so existing tests are unaffected
        lenient().when(dunningAttemptRepository.findLeaseExpiredV1Attempts(any()))
                .thenReturn(List.of());
    }

    // -------------------------------------------------------------------------
    // recoverStaleInitiated
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("recoverStaleInitiated")
    class RecoverStaleInitiated {

        @Test
        @DisplayName("stale INITIATED log with piId set — marks log FAILED and attempt FAILED (double-charge risk)")
        void staleInitiatedLog_withPiId_haltsWithDoubleChargeRisk() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED)
                    .updatedAt(staleTime)
                    .build();

            DunningAttempt inProgressAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).piId(300L)
                    .updatedAt(staleTime)
                    .build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(initiatedLog));
            when(executionLogRepository.findById(10L))
                    .thenReturn(Optional.of(initiatedLog));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(inProgressAttempt));

            recoveryService.recoverStaleInitiated();

            // Execution log must be marked FAILED
            ArgumentCaptor<DunningExecutionLog> logCap =
                    ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(logCap.capture());
            assertThat(logCap.getValue().getState()).isEqualTo(ExecutionState.FAILED);

            // Attempt must be marked FAILED (not reset to SCHEDULED) because piId is set —
            // Phase B may have succeeded and resetting would cause a double charge.
            ArgumentCaptor<DunningAttempt> attCap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository).save(attCap.capture());
            assertThat(attCap.getValue().getStatus()).isEqualTo(DunningStatus.FAILED);
            assertThat(attCap.getValue().getPiId()).isEqualTo(300L);
            assertThat(attCap.getValue().getLastError()).contains("RECOVERY_DOUBLE_CHARGE_RISK");
        }

        @Test
        @DisplayName("stale INITIATED log with null piId — safely resets attempt to SCHEDULED")
        void staleInitiatedLog_withNullPiId_safelyResetsToScheduled() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(null)
                    .idempotencyKey("dunning:v1:200:0")
                    .state(ExecutionState.INITIATED)
                    .updatedAt(staleTime)
                    .build();

            DunningAttempt inProgressAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).piId(null)
                    .updatedAt(staleTime)
                    .build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(initiatedLog));
            when(executionLogRepository.findById(10L))
                    .thenReturn(Optional.of(initiatedLog));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(inProgressAttempt));

            recoveryService.recoverStaleInitiated();

            ArgumentCaptor<DunningExecutionLog> logCap =
                    ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(logCap.capture());
            assertThat(logCap.getValue().getState()).isEqualTo(ExecutionState.FAILED);

            // piId is null → no gateway call was made → safe to reset to SCHEDULED
            ArgumentCaptor<DunningAttempt> attCap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository).save(attCap.capture());
            assertThat(attCap.getValue().getStatus()).isEqualTo(DunningStatus.SCHEDULED);
            assertThat(attCap.getValue().getPiId()).isNull();
        }

        @Test
        @DisplayName("no stale INITIATED logs — does nothing")
        void noStaleInitiatedLogs_doesNothing() {
            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(Collections.emptyList());

            recoveryService.recoverStaleInitiated();

            verifyNoInteractions(dunningAttemptRepository);
            verify(executionLogRepository, never()).save(any());
        }

        @Test
        @DisplayName("stale INITIATED log already resolved by another node — skipped safely")
        void staleInitiatedLog_alreadyResolved_skipped() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED)
                    .updatedAt(staleTime)
                    .build();

            // Another node resolved it between the scan and the fresh load
            DunningExecutionLog resolvedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.SUCCESS)
                    .build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(initiatedLog));
            when(executionLogRepository.findById(10L))
                    .thenReturn(Optional.of(resolvedLog)); // stale by the time we reload

            recoveryService.recoverStaleInitiated();

            verify(executionLogRepository, never()).save(any());
            verifyNoInteractions(dunningAttemptRepository);
        }

        @Test
        @DisplayName("stale INITIATED log with already-terminal attempt — log marked FAILED, attempt skipped")
        void staleInitiatedLog_attemptAlreadyTerminal_logMarkedFailedAttemptSkipped() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED)
                    .updatedAt(staleTime)
                    .build();

            DunningAttempt successAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.SUCCESS).piId(300L)
                    .build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(initiatedLog));
            when(executionLogRepository.findById(10L))
                    .thenReturn(Optional.of(initiatedLog));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(successAttempt)); // already SUCCESS — don't reset

            recoveryService.recoverStaleInitiated();

            // Log is marked FAILED
            ArgumentCaptor<DunningExecutionLog> logCap =
                    ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(logCap.capture());
            assertThat(logCap.getValue().getState()).isEqualTo(ExecutionState.FAILED);

            // Attempt is NOT reset (already terminal)
            verify(dunningAttemptRepository, never()).save(any());
        }

        @Test
        @DisplayName("one log fails to reset — error isolated, other logs continue")
        void oneLogFails_errorIsolated_othersProcessed() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog log1 = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED).updatedAt(staleTime).build();

            DunningExecutionLog log2 = DunningExecutionLog.builder()
                    .id(11L).attemptId(201L).piId(301L)
                    .idempotencyKey("dunning:v1:201:301")
                    .state(ExecutionState.INITIATED).updatedAt(staleTime).build();

            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(201L).subscriptionId(21L).invoiceId(61L)
                    .status(DunningStatus.IN_PROGRESS).piId(301L).build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(log1, log2));
            when(executionLogRepository.findById(10L))
                    .thenThrow(new RuntimeException("DB error"));
            when(executionLogRepository.findById(11L))
                    .thenReturn(Optional.of(log2));
            when(dunningAttemptRepository.findById(201L))
                    .thenReturn(Optional.of(attempt2));

            // Should not throw; log1 error is swallowed, log2 is processed
            recoveryService.recoverStaleInitiated();

            verify(executionLogRepository).save(any()); // log2 saved
            verify(dunningAttemptRepository).save(any()); // attempt2 reset
        }
    }

    // -------------------------------------------------------------------------
    // resetStaleInProgress
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("resetStaleInProgress")
    class ResetStaleInProgress {

        @Test
        @DisplayName("stale IN_PROGRESS with no PI and no execution log — reset to SCHEDULED")
        void staleInProgress_noPiNoLog_resetsToScheduled() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_IN_PROGRESS_MINUTES + 5);

            DunningAttempt staleAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS)
                    .updatedAt(staleTime)
                    .build(); // piId intentionally null

            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleAttempt));
            when(executionLogRepository.findByAttemptId(200L))
                    .thenReturn(Collections.emptyList());
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(staleAttempt));

            recoveryService.resetStaleInProgress();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository).save(cap.capture());
            assertThat(cap.getValue().getStatus()).isEqualTo(DunningStatus.SCHEDULED);
        }

        @Test
        @DisplayName("stale IN_PROGRESS with execution log — skip (handled by recoverStaleInitiated)")
        void staleInProgress_withExecutionLog_skipped() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_IN_PROGRESS_MINUTES + 5);

            DunningAttempt staleAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).updatedAt(staleTime).build();

            DunningExecutionLog existingLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED).build();

            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleAttempt));
            when(executionLogRepository.findByAttemptId(200L))
                    .thenReturn(List.of(existingLog));

            recoveryService.resetStaleInProgress();

            verify(dunningAttemptRepository, never()).save(any());
        }

        @Test
        @DisplayName("no stale IN_PROGRESS attempts — does nothing")
        void noStaleAttempts_doesNothing() {
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(Collections.emptyList());

            recoveryService.resetStaleInProgress();

            verifyNoInteractions(executionLogRepository);
        }

        @Test
        @DisplayName("stale IN_PROGRESS already resolved (piId set) — skipped on fresh load")
        void staleInProgress_resolvedByLiveNode_skipped() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_IN_PROGRESS_MINUTES + 5);

            DunningAttempt staleAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).updatedAt(staleTime).build();

            // Between scan and fresh load, a live node advanced Phase A and set piId
            DunningAttempt freshAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).piId(300L).build();

            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleAttempt));
            when(executionLogRepository.findByAttemptId(200L))
                    .thenReturn(Collections.emptyList());
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(freshAttempt)); // piId now set

            recoveryService.resetStaleInProgress();

            verify(dunningAttemptRepository, never()).save(any());
        }

        @Test
        @DisplayName("stale IN_PROGRESS already SCHEDULED (resolved between scan and lock) — skipped")
        void staleInProgress_alreadyScheduled_skipped() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_IN_PROGRESS_MINUTES + 5);

            DunningAttempt staleAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).updatedAt(staleTime).build();

            // Another recovery thread already reset this to SCHEDULED
            DunningAttempt scheduledAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.SCHEDULED).build();

            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleAttempt));
            when(executionLogRepository.findByAttemptId(200L))
                    .thenReturn(Collections.emptyList());
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));

            recoveryService.resetStaleInProgress();

            verify(dunningAttemptRepository, never()).save(any());
        }
    }

    // -------------------------------------------------------------------------
    // recoverAll
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("recoverAll")
    class RecoverAll {

        @Test
        @DisplayName("recoverAll delegates to both recovery paths")
        void recoverAll_invokesBothRecoveryPaths() {
            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(Collections.emptyList());
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(Collections.emptyList());

            recoveryService.recoverAll();

            verify(executionLogRepository).findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any());
            verify(dunningAttemptRepository).findStaleInProgressV1Attempts(any());
        }
    }

    // -------------------------------------------------------------------------
    // P2-3 — Recovery Stress Testing
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("P2-3: Recovery Stress Testing")
    class RecoveryStressTesting {

        @Test
        @DisplayName("bulk 100 stale INITIATED logs with piId set — all logs FAILED, all attempts FAILED (double-charge risk)")
        void bulk_100_staleInitiatedLogs_withPiId_allHaltedAsFailed() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            List<DunningExecutionLog> staleLogs = new ArrayList<>();
            List<DunningAttempt>      staleAttempts = new ArrayList<>();

            for (int i = 0; i < 100; i++) {
                long logId     = 1000L + i;
                long attemptId = 2000L + i;
                long piId      = 3000L + i;

                DunningExecutionLog log = DunningExecutionLog.builder()
                        .id(logId).attemptId(attemptId).piId(piId)
                        .idempotencyKey("dunning:v1:" + attemptId + ":" + piId)
                        .state(ExecutionState.INITIATED).updatedAt(staleTime)
                        .build();
                staleLogs.add(log);

                DunningAttempt attempt = DunningAttempt.builder()
                        .id(attemptId).subscriptionId(5000L + i).invoiceId(6000L + i)
                        .status(DunningStatus.IN_PROGRESS).piId(piId).updatedAt(staleTime)
                        .build();
                staleAttempts.add(attempt);
            }

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(staleLogs);

            for (int i = 0; i < 100; i++) {
                DunningExecutionLog log     = staleLogs.get(i);
                DunningAttempt      attempt = staleAttempts.get(i);
                when(executionLogRepository.findById(log.getId()))
                        .thenReturn(Optional.of(log));
                when(dunningAttemptRepository.findById(attempt.getId()))
                        .thenReturn(Optional.of(attempt));
            }

            recoveryService.recoverStaleInitiated();

            ArgumentCaptor<DunningExecutionLog> logCap = ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository, times(100)).save(logCap.capture());
            assertThat(logCap.getAllValues())
                    .allMatch(l -> l.getState() == ExecutionState.FAILED);

            // All attempts have piId set → all halted as FAILED to avoid double-charge
            ArgumentCaptor<DunningAttempt> attCap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, times(100)).save(attCap.capture());
            assertThat(attCap.getAllValues())
                    .allMatch(a -> a.getStatus() == DunningStatus.FAILED
                            && a.getLastError() != null
                            && a.getLastError().contains("RECOVERY_DOUBLE_CHARGE_RISK"));
        }

        @Test
        @DisplayName("mixed state — only INITIATED logs older than threshold are in scan; SUCCESS/FAILED logs untouched")
        void mixedLogStates_onlyStaleInitiatedProcessed() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            // findByStateAndUpdatedAtBefore only returns INITIATED logs — SUCCESS/FAILED filtered by query.
            // Among the returned INITIATED logs, some have been resolved between scan and fresh load.
            DunningExecutionLog staleLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED).updatedAt(staleTime).build();

            DunningExecutionLog resolvedByLiveNode = DunningExecutionLog.builder()
                    .id(11L).attemptId(201L).piId(301L)
                    .idempotencyKey("dunning:v1:201:301")
                    .state(ExecutionState.INITIATED).updatedAt(staleTime).build();

            DunningAttempt inProgressAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).piId(300L).updatedAt(staleTime).build();

            // resolvedByLiveNode's fresh load shows SUCCESS (live node resolved it)
            DunningExecutionLog freshResolved = DunningExecutionLog.builder()
                    .id(11L).attemptId(201L).piId(301L)
                    .idempotencyKey("dunning:v1:201:301")
                    .state(ExecutionState.SUCCESS).build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(staleLog, resolvedByLiveNode));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(staleLog));
            when(executionLogRepository.findById(11L)).thenReturn(Optional.of(freshResolved));
            when(dunningAttemptRepository.findById(200L)).thenReturn(Optional.of(inProgressAttempt));

            recoveryService.recoverStaleInitiated();

            // Only the truly stale log (id=10) is marked FAILED and its attempt processed
            ArgumentCaptor<DunningExecutionLog> logCap = ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository, times(1)).save(logCap.capture());
            assertThat(logCap.getValue().getId()).isEqualTo(10L);
            assertThat(logCap.getValue().getState()).isEqualTo(ExecutionState.FAILED);

            // Attempt 200 has piId=300L set → halted as FAILED (double-charge risk)
            ArgumentCaptor<DunningAttempt> attCap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, times(1)).save(attCap.capture());
            assertThat(attCap.getValue().getStatus()).isEqualTo(DunningStatus.FAILED);
            assertThat(attCap.getValue().getLastError()).contains("RECOVERY_DOUBLE_CHARGE_RISK");
        }

        @Test
        @DisplayName("recovery concurrent with live scheduler — all INITIATED logs resolved by live node → recovery skips all")
        void recovery_concurrent_with_scheduler_allAlreadyResolvedByLiveNode() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            List<DunningExecutionLog> staleLogs = List.of(
                    DunningExecutionLog.builder().id(10L).attemptId(200L).piId(300L)
                            .idempotencyKey("dunning:v1:200:300")
                            .state(ExecutionState.INITIATED).updatedAt(staleTime).build(),
                    DunningExecutionLog.builder().id(11L).attemptId(201L).piId(301L)
                            .idempotencyKey("dunning:v1:201:301")
                            .state(ExecutionState.INITIATED).updatedAt(staleTime).build(),
                    DunningExecutionLog.builder().id(12L).attemptId(202L).piId(302L)
                            .idempotencyKey("dunning:v1:202:302")
                            .state(ExecutionState.INITIATED).updatedAt(staleTime).build()
            );

            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(staleLogs);
            // Fresh loads show all three already resolved by the live scheduler
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(
                    DunningExecutionLog.builder().id(10L).state(ExecutionState.SUCCESS).build()));
            when(executionLogRepository.findById(11L)).thenReturn(Optional.of(
                    DunningExecutionLog.builder().id(11L).state(ExecutionState.FAILED).build()));
            when(executionLogRepository.findById(12L)).thenReturn(Optional.of(
                    DunningExecutionLog.builder().id(12L).state(ExecutionState.SUCCESS).build()));

            recoveryService.recoverStaleInitiated();

            // All three skipped — recovery must not overwrite live-node results
            verify(executionLogRepository, never()).save(any());
            verifyNoInteractions(dunningAttemptRepository);
        }

        @Test
        @DisplayName("bulk 50 stale IN_PROGRESS-null-pi attempts — all reset to SCHEDULED")
        void bulk_50_staleInProgress_nullPi_allResetToScheduled() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_IN_PROGRESS_MINUTES + 5);

            List<DunningAttempt> staleAttempts = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                staleAttempts.add(DunningAttempt.builder()
                        .id(2000L + i).subscriptionId(3000L + i).invoiceId(4000L + i)
                        .status(DunningStatus.IN_PROGRESS).updatedAt(staleTime)
                        .build()); // piId intentionally null
            }

            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(staleAttempts);

            for (DunningAttempt attempt : staleAttempts) {
                when(executionLogRepository.findByAttemptId(attempt.getId()))
                        .thenReturn(Collections.emptyList());
                when(dunningAttemptRepository.findById(attempt.getId()))
                        .thenReturn(Optional.of(attempt));
            }

            recoveryService.resetStaleInProgress();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, times(50)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .allMatch(a -> a.getStatus() == DunningStatus.SCHEDULED);
        }

        @Test
        @DisplayName("recoverAll — mixed stale INITIATED logs and stale IN_PROGRESS attempts — both paths exercised")
        void recoverAll_bothPathsExercised_noCrossContamination() {
            LocalDateTime staleTime = LocalDateTime.now()
                    .minusMinutes(DunningRecoveryService.STALE_INITIATED_MINUTES + 5);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(10L).attemptId(200L).piId(300L)
                    .idempotencyKey("dunning:v1:200:300")
                    .state(ExecutionState.INITIATED).updatedAt(staleTime).build();

            DunningAttempt inProgressAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.IN_PROGRESS).piId(300L).updatedAt(staleTime).build();

            DunningAttempt staleNoLog = DunningAttempt.builder()
                    .id(201L).subscriptionId(21L).invoiceId(61L)
                    .status(DunningStatus.IN_PROGRESS).updatedAt(staleTime)
                    .build(); // piId null — crash before Phase A completed

            // Scenario 1: stale INITIATED log (belongs to attempt 200)
            when(executionLogRepository.findByStateAndUpdatedAtBefore(eq(ExecutionState.INITIATED), any()))
                    .thenReturn(List.of(initiatedLog));
            when(executionLogRepository.findById(10L)).thenReturn(Optional.of(initiatedLog));
            when(dunningAttemptRepository.findById(200L)).thenReturn(Optional.of(inProgressAttempt));

            // Scenario 2: stale IN_PROGRESS without PI or log (attempt 201)
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleNoLog));
            when(executionLogRepository.findByAttemptId(201L)).thenReturn(Collections.emptyList());
            when(dunningAttemptRepository.findById(201L)).thenReturn(Optional.of(staleNoLog));

            recoveryService.recoverAll();

            // Path 1: execution log 10 marked FAILED
            ArgumentCaptor<DunningExecutionLog> logCap = ArgumentCaptor.forClass(DunningExecutionLog.class);
            verify(executionLogRepository).save(logCap.capture());
            assertThat(logCap.getValue().getState()).isEqualTo(ExecutionState.FAILED);

            ArgumentCaptor<DunningAttempt> attCap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, times(2)).save(attCap.capture());

            // Attempt 200: piId=300L set → FAILED (double-charge risk, cannot blindly reschedule)
            DunningAttempt att200 = attCap.getAllValues().stream()
                    .filter(a -> a.getId().equals(200L)).findFirst().orElseThrow();
            assertThat(att200.getStatus()).isEqualTo(DunningStatus.FAILED);
            assertThat(att200.getLastError()).contains("RECOVERY_DOUBLE_CHARGE_RISK");

            // Attempt 201: piId null → SCHEDULED (no gateway call was made, safe to retry)
            DunningAttempt att201 = attCap.getAllValues().stream()
                    .filter(a -> a.getId().equals(201L)).findFirst().orElseThrow();
            assertThat(att201.getStatus()).isEqualTo(DunningStatus.SCHEDULED);
        }
    }
}
