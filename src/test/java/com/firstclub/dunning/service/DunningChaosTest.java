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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P2 — Chaos Engineering + Race Condition Proofing for the V1 dunning pipeline.
 *
 * <p>Validates correctness under concurrency, partial failure, and adversarial timing:
 * <ul>
 *   <li>P2-1: Race condition guards (processingLock, Phase A re-check, execution log uniqueness)</li>
 *   <li>P2-2: JVM crash simulation (crash between phases, gateway exception, Phase C failure)</li>
 *   <li>P2-2: DB failure injection (constraint violation, FK error, subscription update failure)</li>
 *   <li>P2-4: Time and edge case safety (boundary timestamps, stale IN_PROGRESS, batch isolation)</li>
 *   <li>P2-5: End-to-end idempotency invariants (at-most-one gateway call, at-most-one SUCCESS)</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("P2 — Dunning Chaos Engineering + Race Condition Proofing")
class DunningChaosTest {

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

    private Subscription     pastDueSub;
    private Invoice          openInvoice;
    private DunningAttempt   scheduledAttempt;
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
        lenient().when(subscriptionRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(pastDueSub));
        lenient().when(invoiceRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(openInvoice));
        lenient().when(subscriptionRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(pastDueSub));
        lenient().when(invoiceRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(openInvoice));

        User user = User.builder().id(1L).email("chaos@test.com")
                .name("Chaos User").status(User.UserStatus.ACTIVE).build();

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

    // ═══════════════════════════════════════════════════════════════════════════
    // P2-1 — Race Condition Hardening
    // ═══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("P2-1: Race Condition Hardening")
    class RaceConditionHardening {

        @Test
        @DisplayName("processingLock — concurrent invocations: only one JVM thread processes the batch")
        void processingLock_concurrentInvocations_onlyOneThreadProcessesBatch() throws Exception {
            // The gateway mock blocks Thread 1 long enough for threads 2–5 to arrive
            // at the processingLock and find it taken.
            CountDownLatch gatewayLatch  = new CountDownLatch(1);
            AtomicInteger  gatewayHits   = new AtomicInteger(0);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenAnswer(inv -> {
                        gatewayHits.incrementAndGet();
                        try { gatewayLatch.await(); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return ChargeOutcome.FAILED;
                    });
            lenient().when(dunningAttemptRepository.countBySubscriptionIdAndStatus(eq(20L), any()))
                    .thenReturn(1L);

            int threads = 5;
            CyclicBarrier      barrier = new CyclicBarrier(threads);
            ExecutorService    pool    = Executors.newFixedThreadPool(threads);
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    dunningService.processDueAttempts();
                    return null;
                }));
            }

            // Wait until Thread 1 is inside the gateway call (holding the lock)
            long deadline = System.currentTimeMillis() + 3_000;
            while (gatewayHits.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }
            // Threads 2–5 have now hit the processingLock and returned (lock was taken)
            Thread.sleep(20);
            gatewayLatch.countDown(); // unblock Thread 1

            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            for (Future<Void> f : futures) f.get();

            assertThat(gatewayHits.get())
                    .as("processingLock must guarantee exactly one JVM thread executes the batch")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("Phase A defensive re-check — attempt already terminal at findById time → gateway never called")
        void phaseA_defensiveRecheck_attemptTerminalByFindById_gatewaySkipped() {
            // Appears in the SKIP LOCKED fetch as SCHEDULED, but a concurrent node
            // already completed it by the time Phase A loads the row.
            DunningAttempt alreadySuccess = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(5))
                    .status(DunningStatus.SUCCESS).piId(300L)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(alreadySuccess));

            dunningService.processDueAttempts();

            verifyNoInteractions(paymentIntentService, paymentGatewayPort, invoiceService);
        }

        @Test
        @DisplayName("execution log race — unique constraint violation on INITIATED insert → gateway not called this cycle")
        void executionLog_uniqueConstraintOnInitiated_gatewaySkippedThisCycle() {
            // Two scheduler nodes both attempt to INSERT an INITIATED row for the same
            // idempotency key. The loser gets a DataIntegrityViolationException.
            // The attempt remains IN_PROGRESS+piId and is recovered on the next cycle.
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(executionLogRepository.save(argThat(log ->
                    log.getState() == ExecutionState.INITIATED)))
                    .thenThrow(new DataIntegrityViolationException("unique_idempotency_key"));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }

        @Test
        @DisplayName("Phase B duplication — SUCCESS already in log → second scheduler invocation never calls gateway")
        void phaseB_successAlreadyInLog_secondInvocationSkipsGateway() {
            DunningAttempt inProgressWithPi = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(5))
                    .status(DunningStatus.IN_PROGRESS).piId(300L)
                    .build();

            DunningExecutionLog successLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.SUCCESS)
                    .build();

            DunningAttempt alreadySuccess = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.SUCCESS).piId(300L).build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(inProgressWithPi));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(inProgressWithPi))  // Phase A (crash-recovery)
                    .thenReturn(Optional.of(alreadySuccess));    // Phase C
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts(); // first invocation
            dunningService.processDueAttempts(); // second invocation — lock released, replays

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // P2-2 — JVM Crash Simulation
    // ═══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("P2-2: JVM Crash Simulation")
    class JvmCrashSimulation {

        @Test
        @DisplayName("crash between Phase A commit and pre-B — next cycle uses existing piId, no new PI created")
        void crash_betweenPhaseA_and_preB_nextCycleReusesPiId() {
            // Post-crash: attempt is IN_PROGRESS with piId persisted; no execution log.
            DunningAttempt crashRecovery = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(30))
                    .status(DunningStatus.IN_PROGRESS).piId(300L)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(crashRecovery));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(crashRecovery));
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            // No new PI created — reused the one from before the crash
            verify(paymentIntentService, never()).createForInvoice(anyLong(), any(), anyString());
            // Gateway called exactly once with the original piId and matching idempotency key
            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
            verify(invoiceService).onPaymentSucceeded(60L);
        }

        @Test
        @DisplayName("crash between pre-B and Phase C — INITIATED log present — retries with same idempotency key")
        void crash_betweenPreB_and_phaseC_initiatedLog_retriesWithSameKey() {
            // Post-crash: INITIATED written, but Phase C never ran → gateway outcome unknown.
            // The INITIATED log means "retry with same key — gateway deduplicates".
            DunningAttempt crashAttempt = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(30))
                    .status(DunningStatus.IN_PROGRESS).piId(300L)
                    .build();

            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.INITIATED)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(crashAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(crashAttempt));
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(initiatedLog));
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            // INITIATED log → proceeds to Phase B with the same idempotency key
            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
            // No new PI created — Phase A took the crash-recovery path (IN_PROGRESS+piId)
            verify(paymentIntentService, never()).createForInvoice(anyLong(), any(), anyString());
        }

        @Test
        @DisplayName("Phase C fails after gateway SUCCESS — exception isolated, batch continues with sibling attempts")
        void crash_phaseC_failsAfterGatewaySuccess_exceptionIsolated_siblingProcessed() {
            // Two attempts: attempt1's Phase C throws on invoice update;
            // attempt2 must still be processed successfully.
            DunningAttempt attempt1 = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(5)).status(DunningStatus.SCHEDULED)
                    .build();

            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(201L).subscriptionId(21L).invoiceId(61L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(4)).status(DunningStatus.SCHEDULED)
                    .build();

            Subscription sub21 = Subscription.builder()
                    .id(21L).user(User.builder().id(2L).email("u2@test.com").name("U2")
                            .status(User.UserStatus.ACTIVE).build())
                    .status(SubscriptionStatus.PAST_DUE)
                    .startDate(LocalDateTime.now().minusMonths(1))
                    .endDate(LocalDateTime.now())
                    .nextBillingDate(LocalDateTime.now())
                    .graceUntil(LocalDateTime.now().plusDays(7))
                    .build();

            Invoice inv61 = Invoice.builder()
                    .id(61L).userId(2L).subscriptionId(21L)
                    .status(InvoiceStatus.OPEN).currency("INR")
                    .totalAmount(new BigDecimal("199.00"))
                    .dueDate(LocalDateTime.now())
                    .periodStart(LocalDateTime.now().minusMonths(1))
                    .periodEnd(LocalDateTime.now().plusMonths(1))
                    .build();

            PaymentIntentDTO pi1 = PaymentIntentDTO.builder()
                    .id(300L).invoiceId(60L).amount(new BigDecimal("299.00")).currency("INR")
                    .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD).clientSecret("cs1").build();
            PaymentIntentDTO pi2 = PaymentIntentDTO.builder()
                    .id(400L).invoiceId(61L).amount(new BigDecimal("199.00")).currency("INR")
                    .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD).clientSecret("cs2").build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(attempt1, attempt2));
            when(subscriptionRepository.findAllById(any()))
                    .thenAnswer(inv -> List.of(pastDueSub, sub21));
            when(invoiceRepository.findAllById(any()))
                    .thenAnswer(inv -> List.of(openInvoice, inv61));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(attempt1));
            when(dunningAttemptRepository.findById(201L))
                    .thenReturn(Optional.of(attempt2));
            when(subscriptionRepository.findById(21L))
                    .thenReturn(Optional.of(sub21));
            when(paymentIntentService.createForInvoice(eq(60L), any(), anyString()))
                    .thenReturn(pi1);
            when(paymentIntentService.createForInvoice(eq(61L), any(), anyString()))
                    .thenReturn(pi2);
            when(paymentGatewayPort.charge(eq(300L), eq("dunning:v1:200:300")))
                    .thenReturn(ChargeOutcome.SUCCESS);
            when(paymentGatewayPort.charge(eq(400L), eq("dunning:v1:201:400")))
                    .thenReturn(ChargeOutcome.SUCCESS);
            // attempt1's Phase C fails — simulates a DB commit error on invoice update
            doThrow(new RuntimeException("Phase C DB commit failure"))
                    .when(invoiceService).onPaymentSucceeded(60L);

            dunningService.processDueAttempts();

            // attempt2 must succeed despite attempt1's Phase C failure
            verify(invoiceService).onPaymentSucceeded(61L);
        }

        @Test
        @DisplayName("Phase A throws DB error — gateway never called, batch continues")
        void crash_phaseA_dbError_gatewayNeverCalled() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenThrow(new RuntimeException("PI service unavailable"));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // P2-2 — DB Failure Injection
    // ═══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("P2-2: DB Failure Injection")
    class DbFailureInjection {

        @Test
        @DisplayName("execution log INITIATED insert fails — gateway not called this cycle, system remains stable")
        void executionLogInitiatedInsert_fails_gatewayNotCalled() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(executionLogRepository.save(argThat(log ->
                    log.getState() == ExecutionState.INITIATED)))
                    .thenThrow(new DataIntegrityViolationException("idx_unique_idempotency_key"));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }

        @Test
        @DisplayName("attempt piId save in Phase A fails — Phase A exception isolated, gateway skipped")
        void phaseA_piIdSave_fails_gatewaySkipped() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            // The save that persists piId throws; the earlier IN_PROGRESS save is unaffected.
            when(dunningAttemptRepository.save(argThat(a ->
                    a.getPiId() != null)))
                    .thenThrow(new RuntimeException("FK violation on pi_id"));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
        }

        @Test
        @DisplayName("subscription update in Phase C fails — exception isolated, does not propagate to scheduler thread")
        void phaseC_subscriptionUpdate_fails_exceptionIsolated() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);
            when(subscriptionRepository.findById(20L))
                    .thenReturn(Optional.of(pastDueSub));
            doThrow(new RuntimeException("subscription table locked"))
                    .when(subscriptionRepository).save(any(Subscription.class));

            // Must not throw — Phase C exception caught by runSingleAttemptPhases
            dunningService.processDueAttempts();

            // Gateway was called before the Phase C failure
            verify(paymentGatewayPort, times(1)).charge(eq(300L), eq(IDEMPOTENCY_KEY));
        }

        @Test
        @DisplayName("gateway throws RuntimeException — treated as FAILED, attempt marked FAILED, batch does not crash")
        void gateway_throwsRuntimeException_treatedAsFailed_batchContinues() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(300L), eq(IDEMPOTENCY_KEY)))
                    .thenThrow(new RuntimeException("gateway connection timeout"));
            lenient().when(dunningAttemptRepository.countBySubscriptionIdAndStatus(eq(20L), any()))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());
            assertThat(cap.getAllValues())
                    .anyMatch(a -> a.getId().equals(200L) && a.getStatus() == DunningStatus.FAILED);
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // P2-4 — Time and Edge Case Safety
    // ═══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("P2-4: Time and Edge Case Safety")
    class TimeAndEdgeCaseSafety {

        @Test
        @DisplayName("attempt scheduled at exactly now — picked up (boundary is inclusive)")
        void attemptDueAtExactlyNow_pickedUp() {
            DunningAttempt exactBoundary = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now())
                    .status(DunningStatus.SCHEDULED)
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(exactBoundary));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(exactBoundary));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(anyLong(), anyString()))
                    .thenReturn(ChargeOutcome.FAILED);
            lenient().when(dunningAttemptRepository.countBySubscriptionIdAndStatus(eq(20L), any()))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, times(1)).charge(anyLong(), anyString());
        }

        @Test
        @DisplayName("IN_PROGRESS+piId not re-selected — concurrent Phase B in flight is not disturbed")
        void inProgressWithPi_notReSelected_concurrentPhaseBUndisturbed() {
            // findV1DueForProcessingWithLock excludes IN_PROGRESS+piId attempts (only selects
            // SCHEDULED or IN_PROGRESS-null-pi). A live Phase B on another node is safe.
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(Collections.emptyList());

            dunningService.processDueAttempts();

            verifyNoInteractions(paymentIntentService, paymentGatewayPort, invoiceService);
        }

        @Test
        @DisplayName("subscription switches to non-PAST_DUE between selection and Phase A — attempt failed, gateway skipped")
        void subscriptionChangedStatus_phaseA_gracefulFail() {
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

        @Test
        @DisplayName("Phase A failure for one attempt in batch — remaining attempts continue processing")
        void batchProcessing_onePhaseAFailure_remainingAttemptsProcessed() {
            DunningAttempt attempt1 = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(5)).status(DunningStatus.SCHEDULED)
                    .build();
            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(201L).subscriptionId(20L).invoiceId(60L).attemptNumber(2)
                    .scheduledAt(LocalDateTime.now().minusMinutes(4)).status(DunningStatus.SCHEDULED)
                    .build();

            PaymentIntentDTO pi2 = PaymentIntentDTO.builder()
                    .id(301L).invoiceId(60L).amount(new BigDecimal("299.00")).currency("INR")
                    .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD).clientSecret("cs2").build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(attempt1, attempt2));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(attempt1));
            when(dunningAttemptRepository.findById(201L))
                    .thenReturn(Optional.of(attempt2));
            // First PI creation (attempt1) throws; second (attempt2) succeeds.
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenThrow(new RuntimeException("PI service unavailable"))
                    .thenReturn(pi2);
            when(paymentGatewayPort.charge(eq(301L), eq("dunning:v1:201:301")))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            // attempt1's Phase A failed — gateway not called for pi1
            verify(paymentGatewayPort, never()).charge(eq(300L), anyString());
            // attempt2 succeeded — invoice updated
            verify(invoiceService).onPaymentSucceeded(60L);
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // P2-5 — End-to-End Idempotency Invariants
    // ═══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("P2-5: End-to-End Idempotency Invariants")
    class IdempotencyInvariants {

        @Test
        @DisplayName("invariant 1 — same idempotencyKey: terminal log blocks gateway across multiple scheduler cycles")
        void invariant1_sameIdempotencyKey_terminalLog_noGatewayCallOnReplay() {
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
            lenient().when(dunningAttemptRepository.countBySubscriptionIdAndStatus(eq(20L), any()))
                    .thenReturn(1L);

            dunningService.processDueAttempts();
            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());
        }

        @Test
        @DisplayName("invariant 2 — same attemptId: Phase C is a no-op when attempt already SUCCESS")
        void invariant2_sameAttemptId_phaseCIdempotent_noDoubleUpdate() {
            scheduledAttempt.setStatus(DunningStatus.IN_PROGRESS);
            scheduledAttempt.setPiId(300L);

            DunningExecutionLog successLog = DunningExecutionLog.builder()
                    .id(1L).attemptId(200L).piId(300L)
                    .idempotencyKey(IDEMPOTENCY_KEY).state(ExecutionState.SUCCESS)
                    .build();

            DunningAttempt alreadySuccess = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L)
                    .status(DunningStatus.SUCCESS).piId(300L).build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(scheduledAttempt))  // Phase A
                    .thenReturn(Optional.of(alreadySuccess));   // Phase C
            when(executionLogRepository.findByIdempotencyKey(IDEMPOTENCY_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts();

            // Phase C must not re-apply invoice or subscription updates
            verify(invoiceService, never()).onPaymentSucceeded(anyLong());
            verify(subscriptionRepository, never()).save(any(Subscription.class));
        }

        @Test
        @DisplayName("invariant 3 — execution log is source of truth: SUCCESS log short-circuits gateway regardless of attempt state")
        void invariant3_executionLog_sourceOfTruth_successLogPreventsGatewayCall() {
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
        }

        @Test
        @DisplayName("invariant 4 — after recovery reset to SCHEDULED with null piId: next cycle generates a new idempotency key")
        void invariant4_recoveryReset_nextCycleUsesNewIdempotencyKey() {
            // Recovery cleared piId and reset status to SCHEDULED.
            // The next scheduler cycle creates a fresh PI (different piId) → different key.
            // This is a new charge attempt, not a duplicate of any prior attempt.
            DunningAttempt recovered = DunningAttempt.builder()
                    .id(200L).subscriptionId(20L).invoiceId(60L).attemptNumber(1)
                    .scheduledAt(LocalDateTime.now().minusMinutes(1))
                    .status(DunningStatus.SCHEDULED)
                    .build(); // piId intentionally null — cleared by recovery

            PaymentIntentDTO newPi = PaymentIntentDTO.builder()
                    .id(999L).invoiceId(60L).amount(new BigDecimal("299.00")).currency("INR")
                    .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD).clientSecret("cs_new").build();

            String newKey = "dunning:v1:200:999";

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(recovered));
            when(dunningAttemptRepository.findById(200L))
                    .thenReturn(Optional.of(recovered));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(newPi);
            when(paymentGatewayPort.charge(eq(999L), eq(newKey)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            // New idempotency key is used — not the original dunning:v1:200:300
            verify(paymentGatewayPort, times(1)).charge(eq(999L), eq(newKey));
            verify(paymentGatewayPort, never()).charge(eq(300L), anyString());
        }
    }
}
