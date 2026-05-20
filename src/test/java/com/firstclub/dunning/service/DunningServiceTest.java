package com.firstclub.dunning.service;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.model.InvoiceStatus;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.billing.service.InvoiceService;
import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import com.firstclub.membership.entity.Subscription;
import com.firstclub.membership.entity.Subscription.SubscriptionStatus;
import com.firstclub.membership.entity.User;
import com.firstclub.membership.repository.SubscriptionRepository;
import com.firstclub.payments.dto.PaymentIntentDTO;
import com.firstclub.payments.model.PaymentIntentStatus;
import com.firstclub.payments.service.PaymentIntentService;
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

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("DunningService Unit Tests")
class DunningServiceTest {

    @Mock private DunningAttemptRepository      dunningAttemptRepository;
    @Mock private DunningExecutionLogRepository executionLogRepository;
    @Mock private SubscriptionRepository        subscriptionRepository;
    @Mock private InvoiceRepository             invoiceRepository;
    @Mock private InvoiceService                invoiceService;
    @Mock private PaymentIntentService          paymentIntentService;
    @Mock private PaymentGatewayPort            paymentGatewayPort;
    @Mock private PlatformTransactionManager    transactionManager;
    @Mock private DunningMetrics                dunningMetrics;
    @Mock private DunningGatewayCircuitBreaker  dunningGatewayCircuitBreaker;
    @Mock private DunningThrottleController     dunningThrottleController;
    @Mock private DunningRetryBudget            dunningRetryBudget;
    @Mock private DunningAlertService           dunningAlertService;
    @Mock private DunningSLOMonitor             dunningSloMonitor;

    @InjectMocks
    private DunningService dunningService;

    private Subscription   pastDueSub;
    private Invoice        openInvoice;
    private DunningAttempt scheduledAttempt;
    private PaymentIntentDTO freshPi;

    private static final String IDEMPOTENCY_KEY = "dunning:v1:200:300";

    @BeforeEach
    void setUp() {
        // CB delegates to the underlying port mock so all existing charge() stubs work unchanged
        lenient().when(dunningGatewayCircuitBreaker.charge(any(), any()))
                .thenAnswer(inv -> paymentGatewayPort.charge(inv.getArgument(0), inv.getArgument(1)));
        lenient().when(dunningThrottleController.currentMode())
                .thenReturn(DunningOperationalMode.NORMAL);
        lenient().when(dunningThrottleController.effectiveBatchSize(any()))
                .thenReturn(100);
        lenient().when(dunningThrottleController.recentFailureRate())
                .thenReturn(0.0);
        lenient().when(dunningRetryBudget.tryConsumeRetryBudget())
                .thenReturn(true);
        lenient().when(dunningRetryBudget.isPerAttemptCapExceeded(anyInt()))
                .thenReturn(false);
        lenient().when(transactionManager.getTransaction(any()))
                .thenReturn(mock(TransactionStatus.class));
        lenient().when(executionLogRepository.findByIdempotencyKey(anyString()))
                .thenReturn(Optional.empty());
        lenient().when(executionLogRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dunningAttemptRepository.findBySubscriptionIdAndStatusIn(anyLong(), any()))
                .thenReturn(Collections.emptyList());

        // P1-6: batch-load defaults — tests need not stub findAllById individually
        lenient().when(subscriptionRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(pastDueSub));
        lenient().when(invoiceRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(openInvoice));
        // Phase C / suspend-check defaults
        lenient().when(subscriptionRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(pastDueSub));
        lenient().when(invoiceRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(openInvoice));

        User user = User.builder().id(1L).email("test@test.com")
                .name("Test User").status(User.UserStatus.ACTIVE).build();

        LocalDateTime now = LocalDateTime.now();
        pastDueSub = Subscription.builder()
                .id(20L).user(user)
                .status(SubscriptionStatus.PAST_DUE)
                .startDate(now.minusMonths(1))
                .endDate(now)
                .nextBillingDate(now)
                .graceUntil(now.plusDays(7))
                .build();

        openInvoice = Invoice.builder()
                .id(60L).userId(1L).subscriptionId(20L)
                .status(InvoiceStatus.OPEN).currency("INR")
                .totalAmount(new BigDecimal("299.00"))
                .dueDate(now)
                .periodStart(now.minusMonths(1))
                .periodEnd(now.plusMonths(1))
                .build();

        scheduledAttempt = DunningAttempt.builder()
                .id(200L).subscriptionId(20L).invoiceId(60L)
                .attemptNumber(1)
                .scheduledAt(now.minusMinutes(5))
                .status(DunningStatus.SCHEDULED)
                .build();

        freshPi = PaymentIntentDTO.builder()
                .id(300L).invoiceId(60L)
                .amount(new BigDecimal("299.00")).currency("INR")
                .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
                .clientSecret("cs_fresh").build();
    }

    // -------------------------------------------------------------------------
    // No due attempts
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("processDueAttempts — no due attempts — does nothing")
    void noDueAttempts_doesNothing() {
        when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                .thenReturn(Collections.emptyList());

        dunningService.processDueAttempts();

        verifyNoInteractions(subscriptionRepository, invoiceRepository,
                paymentIntentService, paymentGatewayPort, invoiceService);
    }

    // -------------------------------------------------------------------------
    // Attempt succeeds
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("attempt succeeds")
    class AttemptSuccess {

        @Test
        @DisplayName("marks attempt SUCCESS, reactivates subscription, cancels remaining")
        void paymentSuccess_activatesSubscription() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            verify(invoiceService).onPaymentSucceeded(60L);

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .anyMatch(a -> a.getId().equals(200L) && a.getStatus() == DunningStatus.SUCCESS);
        }
    }

    // -------------------------------------------------------------------------
    // Attempt fails
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("attempt fails")
    class AttemptFailed {

        @Test
        @DisplayName("marks attempt FAILED; subscription stays PAST_DUE when more remain")
        void paymentFails_morePendingAttempts_subscriptionStaysPastDue() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(2L);

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .anyMatch(a -> a.getId().equals(200L) && a.getStatus() == DunningStatus.FAILED);

            verify(subscriptionRepository, never()).save(argThat(s ->
                    s.getStatus() == SubscriptionStatus.SUSPENDED));
        }

        @Test
        @DisplayName("marks attempt FAILED and SUSPENDS subscription when no more remain")
        void paymentFails_noMoreAttempts_suspensSubscription() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(0L);

            dunningService.processDueAttempts();

            ArgumentCaptor<Subscription> subCap = ArgumentCaptor.forClass(Subscription.class);
            verify(subscriptionRepository).save(subCap.capture());
            assertThat(subCap.getValue().getStatus()).isEqualTo(SubscriptionStatus.SUSPENDED);
            assertThat(subCap.getValue().getGraceUntil()).isNull();
        }

        @Test
        @DisplayName("subscription no longer PAST_DUE — attempt skipped gracefully")
        void subscriptionNotPastDue_skipsAttempt() {
            pastDueSub.setStatus(SubscriptionStatus.ACTIVE);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));

            dunningService.processDueAttempts();

            verifyNoInteractions(paymentIntentService, paymentGatewayPort, invoiceService);
            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .anyMatch(a -> a.getId().equals(200L) && a.getStatus() == DunningStatus.FAILED);
        }
    }

    // -------------------------------------------------------------------------
    // Phase A idempotency and retry safety (P1-4)
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Phase A idempotency and retry safety")
    class PhaseAIdempotency {

        @Test
        @DisplayName("IN_PROGRESS + null piId — Phase A re-entry creates PI and calls gateway exactly once")
        void inProgress_nullPiId_reentryProcessesNormally() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS); // piId stays null

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            verify(paymentIntentService).createForInvoice(anyLong(), any(), anyString());
            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
        }

        @Test
        @DisplayName("IN_PROGRESS + existing piId — Phase A skips PI creation, proceeds to gateway with existing piId")
        void inProgress_existingPiId_noDuplicatePICreation() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            verify(paymentIntentService, never()).createForInvoice(anyLong(), any(), anyString());
            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
        }

        @Test
        @DisplayName("terminal state (SUCCESS) in selection — Phase A skips without side-effects")
        void terminalState_phaseASkipsGracefully() {
            scheduledAttempt.setStatus(DunningStatus.SUCCESS);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));

            dunningService.processDueAttempts();

            verifyNoInteractions(paymentIntentService, paymentGatewayPort, invoiceService);
        }
    }

    // -------------------------------------------------------------------------
    // P1-5: Exactly-once enforcement via execution log
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Exactly-once enforcement (P1-5)")
    class ExactlyOnceEnforcement {

        @Test
        @DisplayName("execution log SUCCESS → gateway skipped, Phase C runs with SUCCESS outcome")
        void executionLog_success_gatewaySkipped() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog successLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.SUCCESS)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
            verify(invoiceService).onPaymentSucceeded(60L);
        }

        @Test
        @DisplayName("execution log INITIATED → gateway retried exactly once with same idempotency key")
        void executionLog_initiated_retryWithSameIdempotencyKey() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.INITIATED)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(initiatedLog));
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
        }

        @Test
        @DisplayName("duplicate scheduler run — FAILED log → gateway not called, Phase C re-applies FAILED outcome")
        void duplicateSchedulerRun_executionLogPreventsDoubleCharge() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog failedLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.FAILED)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(failedLog));
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(0L);

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }

        @Test
        @DisplayName("cancelRemainingAttempts — IN_PROGRESS sibling with piId NOT cancelled")
        void cancelRemainingAttempts_inProgressWithPi_notCancelled() {
            DunningAttempt sibling = DunningAttempt.builder()
                    .id(201L).subscriptionId(20L).invoiceId(60L).attemptNumber(2)
                    .scheduledAt(LocalDateTime.now().plusHours(6))
                    .status(DunningStatus.IN_PROGRESS)
                    .piId(400L)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);
            when(dunningAttemptRepository.findBySubscriptionIdAndStatusIn(eq(20L), any()))
                    .thenReturn(List.of(sibling));

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .noneMatch(a -> a.getId().equals(201L) && a.getStatus() == DunningStatus.FAILED);
        }

        @Test
        @DisplayName("cancelRemainingAttempts — IN_PROGRESS sibling with null piId IS cancelled")
        void cancelRemainingAttempts_inProgressNullPi_cancelled() {
            DunningAttempt sibling = DunningAttempt.builder()
                    .id(201L).subscriptionId(20L).invoiceId(60L).attemptNumber(2)
                    .scheduledAt(LocalDateTime.now().plusHours(6))
                    .status(DunningStatus.IN_PROGRESS)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);
            when(dunningAttemptRepository.findBySubscriptionIdAndStatusIn(eq(20L), any()))
                    .thenReturn(List.of(sibling));

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .anyMatch(a -> a.getId().equals(201L) && a.getStatus() == DunningStatus.FAILED);
        }
    }

    // -------------------------------------------------------------------------
    // P1-6: Batch execution hardening
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Batch execution (P1-6)")
    class BatchExecution {

        @Test
        @DisplayName("batch loading — findAllById called for subscriptions and invoices per chunk")
        void batchLoading_usesFindAllById() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            verify(subscriptionRepository).findAllById(any());
            verify(invoiceRepository).findAllById(any());
        }

        @Test
        @DisplayName("processingLock — lock released after run, sequential invocation processes normally")
        void processingLock_lockReleasedAfterRun() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(Collections.emptyList());

            dunningService.processDueAttempts();
            dunningService.processDueAttempts();

            verify(dunningAttemptRepository, times(2)).findV1DueForProcessingWithLock(any());
        }
    }

    // -------------------------------------------------------------------------
    // P1-7: Distributed safety, Phase C idempotency, metrics
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Distributed safety (P1-7)")
    class DistributedSafety {

        @Test
        @DisplayName("SKIP LOCKED query is used — findV1DueForProcessingWithLock, not findV1DueForProcessing")
        void skipLockedQuery_isUsedForSelection() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(Collections.emptyList());

            dunningService.processDueAttempts();

            verify(dunningAttemptRepository).findV1DueForProcessingWithLock(any());
            verify(dunningAttemptRepository, never()).findV1DueForProcessing(any());
        }

        @Test
        @DisplayName("Phase C — attempt already SUCCESS (prior Phase C committed) → Phase C is a no-op")
        void phaseC_attemptAlreadySuccess_isNoOp() {
            // Scenario: Phase A completed (IN_PROGRESS+piId), execution log has SUCCESS,
            // but a prior Phase C already committed the SUCCESS status.  A second Phase C
            // invocation (crash-recovery replay) must not re-apply invoice/sub updates.
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog successLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.SUCCESS)
                    .build();

            // Phase A's findById returns IN_PROGRESS+piId (crash-recovery path).
            // Phase C's findById returns an attempt that is already SUCCESS.
            DunningAttempt alreadySuccess = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.SUCCESS).piId(300L).build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt))   // Phase A load
                    .thenReturn(Optional.of(alreadySuccess));     // Phase C load
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts();

            // Phase C must NOT re-apply invoice or subscription updates
            verify(invoiceService, never()).onPaymentSucceeded(anyLong());
            verify(subscriptionRepository, never()).save(any());
        }

        @Test
        @DisplayName("Phase C — attempt already FAILED (prior Phase C committed) → Phase C is a no-op")
        void phaseC_attemptAlreadyFailed_isNoOp() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog failedLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.FAILED)
                    .build();

            DunningAttempt alreadyFailed = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.FAILED).piId(300L).build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt))
                    .thenReturn(Optional.of(alreadyFailed));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(failedLog));

            dunningService.processDueAttempts();

            // Phase C must not attempt a second suspension or fail-attempt save
            verify(dunningAttemptRepository, never()).save(argThat(a ->
                    a.getId().equals(200L) && a.getStatus() == DunningStatus.FAILED
                            && a.getLastError() != null && a.getLastError().contains("gateway")));
        }
    }

    // -------------------------------------------------------------------------
    // P1-7: Observability / metrics
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Observability / metrics (P1-7)")
    class Observability {

        @Test
        @DisplayName("gateway SUCCESS increments gatewaySuccess and attemptsProcessed counters")
        void metrics_gatewaySuccess_incrementsCounters() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            assertThat(dunningService.getGatewaySuccess()).isEqualTo(1);
            assertThat(dunningService.getGatewayFailed()).isEqualTo(0);
            assertThat(dunningService.getAttemptsProcessed()).isEqualTo(1);
            assertThat(dunningService.getAttemptsFailed()).isEqualTo(0);
        }

        @Test
        @DisplayName("gateway FAILED increments gatewayFailed, attemptsFailed, and attemptsProcessed")
        void metrics_gatewayFailed_incrementsCounters() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(20L, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            assertThat(dunningService.getGatewayFailed()).isEqualTo(1);
            assertThat(dunningService.getGatewaySuccess()).isEqualTo(0);
            assertThat(dunningService.getAttemptsProcessed()).isEqualTo(1);
            assertThat(dunningService.getAttemptsFailed()).isEqualTo(1);
        }

        @Test
        @DisplayName("outcome resolved from execution log — gateway counters not incremented")
        void metrics_cachedOutcome_noGatewayCounterIncrement() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog successLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.SUCCESS)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts();

            // No live gateway call → gateway counters stay zero
            assertThat(dunningService.getGatewaySuccess()).isEqualTo(0);
            assertThat(dunningService.getGatewayFailed()).isEqualTo(0);
            assertThat(dunningService.getAttemptsProcessed()).isEqualTo(1);
        }
    }
}
