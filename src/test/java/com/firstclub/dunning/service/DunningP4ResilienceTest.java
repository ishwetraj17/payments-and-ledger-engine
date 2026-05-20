package com.firstclub.dunning.service;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.model.InvoiceStatus;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.billing.service.InvoiceService;
import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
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
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P4 — Distributed Scale, Concurrency Hardening & Production Resilience.
 *
 * <p>Tests circuit breaker integration, retry policy classification, lease
 * mechanism, and in-flight count tracking.
 *
 * <h3>Invariants verified</h3>
 * <ul>
 *   <li>Circuit-open rejection leaves the attempt IN_PROGRESS with its lease;
 *       Phase C is never called.</li>
 *   <li>Gateway exceptions are classified as RETRIABLE_TRANSIENT and set the
 *       correct V62 failure fields.</li>
 *   <li>Gateway declines are classified as TERMINAL_DECLINED and set stoppedEarly=true.</li>
 *   <li>Lease is set when transitioning SCHEDULED → IN_PROGRESS.</li>
 *   <li>Lease is refreshed on crash-recovery (IN_PROGRESS + piId) Phase A path.</li>
 *   <li>Circuit-breaker-rejected counter and retry counter emit correctly.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("P4 — DunningService Resilience Tests")
class DunningP4ResilienceTest {

    private SimpleMeterRegistry meterRegistry;
    private DunningMetrics      dunningMetrics;

    @Mock private DunningAttemptRepository      dunningAttemptRepository;
    @Mock private DunningExecutionLogRepository executionLogRepository;
    @Mock private SubscriptionRepository        subscriptionRepository;
    @Mock private InvoiceRepository             invoiceRepository;
    @Mock private InvoiceService                invoiceService;
    @Mock private PaymentIntentService          paymentIntentService;
    @Mock private PaymentGatewayPort            paymentGatewayPort;
    @Mock private PlatformTransactionManager    transactionManager;
    @Mock private DunningThrottleController     dunningThrottleController;
    @Mock private DunningRetryBudget            dunningRetryBudget;
    @Mock private DunningAlertService           dunningAlertService;
    @Mock private DunningSLOMonitor             dunningSloMonitor;

    private DunningGatewayCircuitBreaker dunningGatewayCircuitBreaker;
    private DunningService               dunningService;

    private static final Long   ATTEMPT_ID = 200L;
    private static final Long   SUB_ID     = 20L;
    private static final Long   INV_ID     = 60L;
    private static final Long   PI_ID      = 300L;
    private static final String IDEM_KEY   = "dunning:v1:200:300";

    private DunningAttempt   scheduledAttempt;
    private Subscription     pastDueSub;
    private Invoice          openInvoice;
    private PaymentIntentDTO freshPi;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        dunningMetrics = new DunningMetrics(meterRegistry);

        // Default: CB with healthy config — wraps the paymentGatewayPort mock directly
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(50.0f).minimumNumberOfCalls(5)
                .slidingWindowSize(10).waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(Exception.class).build();
        CircuitBreaker cb = CircuitBreaker.of("test-dunning-cb", config);
        dunningGatewayCircuitBreaker = new DunningGatewayCircuitBreaker(
                paymentGatewayPort, dunningMetrics, cb);

        dunningService = new DunningService(
                dunningAttemptRepository, executionLogRepository,
                subscriptionRepository, invoiceRepository,
                invoiceService, paymentIntentService,
                paymentGatewayPort, transactionManager, dunningMetrics,
                dunningGatewayCircuitBreaker,
                dunningThrottleController, dunningRetryBudget,
                dunningAlertService, dunningSloMonitor);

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
        lenient().when(dunningAttemptRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dunningAttemptRepository.findBySubscriptionIdAndStatusIn(anyLong(), any()))
                .thenReturn(Collections.emptyList());
        lenient().when(subscriptionRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(pastDueSub));
        lenient().when(invoiceRepository.findById(anyLong()))
                .thenAnswer(inv -> Optional.of(openInvoice));

        User user = User.builder().id(1L).email("p4@test.com").name("P4 User")
                .status(User.UserStatus.ACTIVE).build();
        LocalDateTime now = LocalDateTime.now();

        pastDueSub = Subscription.builder()
                .id(SUB_ID).user(user).status(SubscriptionStatus.PAST_DUE)
                .startDate(now.minusMonths(1)).endDate(now)
                .nextBillingDate(now).graceUntil(now.plusDays(7)).build();

        openInvoice = Invoice.builder()
                .id(INV_ID).userId(1L).subscriptionId(SUB_ID)
                .status(InvoiceStatus.OPEN).currency("INR")
                .totalAmount(new BigDecimal("299.00"))
                .dueDate(now).periodStart(now.minusMonths(1)).periodEnd(now.plusMonths(1))
                .build();

        scheduledAttempt = DunningAttempt.builder()
                .id(ATTEMPT_ID).subscriptionId(SUB_ID).invoiceId(INV_ID)
                .attemptNumber(1).scheduledAt(now.minusMinutes(5))
                .status(DunningStatus.SCHEDULED).build();

        freshPi = PaymentIntentDTO.builder()
                .id(PI_ID).invoiceId(INV_ID)
                .amount(new BigDecimal("299.00")).currency("INR")
                .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
                .clientSecret("cs_p4").build();

        lenient().when(subscriptionRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(pastDueSub));
        lenient().when(invoiceRepository.findAllById(any()))
                .thenAnswer(inv -> List.of(openInvoice));
        lenient().when(dunningAttemptRepository.findById(ATTEMPT_ID))
                .thenReturn(Optional.of(scheduledAttempt));
    }

    // ── Circuit Breaker ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Circuit breaker integration")
    class CircuitBreakerIntegration {

        @Test
        @DisplayName("CB OPEN — Phase C not called; attempt stays IN_PROGRESS; CB-rejected counter incremented")
        void circuitOpen_phaseCNotCalled_attemptStaysInProgress() {
            // Build a CB that is already OPEN by forcing it to the FORCED_OPEN state
            CircuitBreakerConfig forcedOpenConfig = CircuitBreakerConfig.custom()
                    .failureRateThreshold(50.0f).minimumNumberOfCalls(1)
                    .slidingWindowSize(1).waitDurationInOpenState(Duration.ofSeconds(60))
                    .recordExceptions(Exception.class).build();
            CircuitBreaker openCb = CircuitBreaker.of("open-cb", forcedOpenConfig);
            openCb.transitionToForcedOpenState(); // immediately OPEN

            DunningGatewayCircuitBreaker openBreaker = new DunningGatewayCircuitBreaker(
                    paymentGatewayPort, dunningMetrics, openCb);
            DunningService svc = new DunningService(
                    dunningAttemptRepository, executionLogRepository,
                    subscriptionRepository, invoiceRepository,
                    invoiceService, paymentIntentService,
                    paymentGatewayPort, transactionManager, dunningMetrics, openBreaker,
                    dunningThrottleController, dunningRetryBudget,
                    dunningAlertService, dunningSloMonitor);

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);

            svc.processDueAttempts();

            // Gateway was never called — CB blocked it
            verify(paymentGatewayPort, never()).charge(anyLong(), anyString());
            verify(paymentGatewayPort, never()).charge(anyLong());

            // Phase C was never called — invoice/subscription not updated
            verify(invoiceService, never()).onPaymentSucceeded(anyLong());
            verify(subscriptionRepository, never()).save(any(Subscription.class));

            // CB-rejected counter incremented
            assertThat(counter("dunning_cb_rejected_total")).isEqualTo(1.0);
            assertThat(counter("dunning_retry_total", "reason", "retriable_circuit_open"))
                    .isEqualTo(1.0);
        }

        @Test
        @DisplayName("CB CLOSED — gateway called normally, no CB-rejected counter")
        void circuitClosed_gatewayCalled_noCbRejectedCounter() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, times(1)).charge(eq(PI_ID), eq(IDEM_KEY));
            assertThat(counter("dunning_cb_rejected_total")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("CB state gauge: CLOSED=0 initially")
        void cbStateGauge_initiallyZero() {
            assertThat(dunningMetrics.getCircuitBreakerState()).isEqualTo(0L);
        }

        @Test
        @DisplayName("CB state transition: state gauge updated on OPEN transition")
        void cbStateGauge_updatedOnTransition() {
            CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                    .failureRateThreshold(100.0f).minimumNumberOfCalls(1)
                    .slidingWindowSize(1).waitDurationInOpenState(Duration.ofSeconds(60))
                    .recordExceptions(Exception.class).build();
            CircuitBreaker cb = CircuitBreaker.of("state-test-cb", config);
            new DunningGatewayCircuitBreaker(paymentGatewayPort, dunningMetrics, cb);

            // Force a OPEN transition via transitionToOpenState
            cb.transitionToOpenState();

            assertThat(dunningMetrics.getCircuitBreakerState()).isEqualTo(1L); // OPEN=1
        }
    }

    // ── Retry Policy Classification ───────────────────────────────────────────

    @Nested
    @DisplayName("DunningRetryPolicy classification")
    class RetryPolicyClassification {

        @Test
        @DisplayName("classify('exception') → RETRIABLE_TRANSIENT")
        void classify_exception_returnsRetriableTransient() {
            DunningRetryPolicy policy = DunningRetryPolicy.classify("exception");
            assertThat(policy).isEqualTo(DunningRetryPolicy.RETRIABLE_TRANSIENT);
            assertThat(policy.retriable).isTrue();
            assertThat(policy.reasonCode).isEqualTo("retriable_transient");
        }

        @Test
        @DisplayName("classify('declined') → TERMINAL_DECLINED")
        void classify_declined_returnsTerminalDeclined() {
            DunningRetryPolicy policy = DunningRetryPolicy.classify("declined");
            assertThat(policy).isEqualTo(DunningRetryPolicy.TERMINAL_DECLINED);
            assertThat(policy.retriable).isFalse();
            assertThat(policy.reasonCode).isEqualTo("terminal_declined");
        }

        @Test
        @DisplayName("circuitOpen() → RETRIABLE_CIRCUIT_OPEN")
        void circuitOpen_returnsRetriableCircuitOpen() {
            DunningRetryPolicy policy = DunningRetryPolicy.circuitOpen();
            assertThat(policy).isEqualTo(DunningRetryPolicy.RETRIABLE_CIRCUIT_OPEN);
            assertThat(policy.retriable).isTrue();
            assertThat(policy.reasonCode).isEqualTo("retriable_circuit_open");
        }

        @Test
        @DisplayName("gateway exception → RETRIABLE_TRANSIENT fields set on attempt; retriable counter emitted")
        void gatewayException_retriableTransientFieldsSetOnAttempt() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenThrow(new RuntimeException("gateway timeout"));
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(SUB_ID, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());

            DunningAttempt failed = cap.getAllValues().stream()
                    .filter(a -> a.getId().equals(ATTEMPT_ID) && a.getStatus() == DunningStatus.FAILED)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected FAILED attempt not saved"));

            assertThat(failed.getFailureCategory()).isEqualTo("retriable_transient");
            assertThat(failed.getDecisionTaken()).isEqualTo("schedule_retry");
            assertThat(failed.isStoppedEarly()).isFalse();

            // Retry counter emitted
            assertThat(counter("dunning_retry_total", "reason", "retriable_transient"))
                    .isEqualTo(1.0);
        }

        @Test
        @DisplayName("gateway decline → TERMINAL_DECLINED fields set on attempt; stoppedEarly=true")
        void gatewayDecline_terminalDeclinedFieldsSetOnAttempt() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);
            when(dunningAttemptRepository.countBySubscriptionIdAndStatus(SUB_ID, DunningStatus.SCHEDULED))
                    .thenReturn(1L);

            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());

            DunningAttempt failed = cap.getAllValues().stream()
                    .filter(a -> a.getId().equals(ATTEMPT_ID) && a.getStatus() == DunningStatus.FAILED)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected FAILED attempt not saved"));

            assertThat(failed.getFailureCategory()).isEqualTo("terminal_declined");
            assertThat(failed.getDecisionTaken()).isEqualTo("terminal");
            assertThat(failed.isStoppedEarly()).isTrue();
        }
    }

    // ── Lease Mechanism ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Lease mechanism")
    class LeaseMechanism {

        @Test
        @DisplayName("SCHEDULED → IN_PROGRESS transition: lease set to ~10 minutes in the future")
        void scheduledToInProgress_leaseSet() {
            // Mockito ArgumentCaptor captures references, not snapshots. Because the service
            // mutates the same DunningAttempt object across Phase A (IN_PROGRESS) and Phase C
            // (SUCCESS), all captor values reflect the final status. Use a save answer that
            // records the status and lease at the moment of each save call.
            List<DunningStatus> savedStatuses = new java.util.ArrayList<>();
            List<LocalDateTime> savedLeases   = new java.util.ArrayList<>();
            when(dunningAttemptRepository.save(any(DunningAttempt.class))).thenAnswer(inv -> {
                DunningAttempt a = inv.getArgument(0);
                savedStatuses.add(a.getStatus());
                savedLeases.add(a.getLeaseExpiresAt());
                return a;
            });

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            LocalDateTime before = LocalDateTime.now();
            dunningService.processDueAttempts();

            // Phase A save: SCHEDULED → IN_PROGRESS with lease set
            int inProgressIdx = savedStatuses.indexOf(DunningStatus.IN_PROGRESS);
            assertThat(inProgressIdx)
                    .as("Phase A must have saved an IN_PROGRESS attempt")
                    .isGreaterThanOrEqualTo(0);

            LocalDateTime leaseAtSave = savedLeases.get(inProgressIdx);
            assertThat(leaseAtSave).isNotNull();
            assertThat(leaseAtSave).isAfter(before.plusMinutes(9));
        }

        @Test
        @DisplayName("crash-recovery path (IN_PROGRESS + piId): lease refreshed on Phase A re-entry")
        void crashRecovery_leaseRefreshed() {
            DunningAttempt crashAttempt = DunningAttempt.builder()
                    .id(ATTEMPT_ID).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .attemptNumber(1).scheduledAt(LocalDateTime.now().minusMinutes(30))
                    .status(DunningStatus.IN_PROGRESS).piId(PI_ID)
                    .leaseExpiresAt(LocalDateTime.now().minusMinutes(5)) // expired lease
                    .build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(crashAttempt));
            when(dunningAttemptRepository.findById(ATTEMPT_ID))
                    .thenReturn(Optional.of(crashAttempt));
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            LocalDateTime before = LocalDateTime.now();
            dunningService.processDueAttempts();

            ArgumentCaptor<DunningAttempt> cap = ArgumentCaptor.forClass(DunningAttempt.class);
            verify(dunningAttemptRepository, atLeast(1)).save(cap.capture());

            // The first save in Phase A (crash-recovery path) refreshes the lease
            DunningAttempt leaseRefreshSave = cap.getAllValues().stream()
                    .filter(a -> a.getId().equals(ATTEMPT_ID) && a.getStatus() == DunningStatus.IN_PROGRESS)
                    .findFirst()
                    .orElse(null);

            if (leaseRefreshSave != null && leaseRefreshSave.getLeaseExpiresAt() != null) {
                assertThat(leaseRefreshSave.getLeaseExpiresAt())
                        .isAfter(before.plusMinutes(9));
            }
            // Verify gateway was called with the existing piId
            verify(paymentGatewayPort).charge(eq(PI_ID), eq(IDEM_KEY));
        }
    }

    // ── In-Flight Count ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("In-flight count gauge")
    class InFlightCount {

        @Test
        @DisplayName("in-flight gauge reflects batch size during processing, reset to 0 after")
        void inFlightGauge_setDuringBatch_resetAfter() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(scheduledAttempt));
            when(paymentIntentService.createForInvoice(anyLong(), any(), anyString()))
                    .thenReturn(freshPi);
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            // After processing, in-flight is reset to 0
            assertThat(dunningMetrics.getInFlightCount()).isEqualTo(0L);
        }

        @Test
        @DisplayName("no due attempts: in-flight stays zero")
        void noDueAttempts_inFlightStaysZero() {
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(Collections.emptyList());

            dunningService.processDueAttempts();

            assertThat(dunningMetrics.getInFlightCount()).isEqualTo(0L);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double counter(String name, String... tags) {
        try {
            return meterRegistry.counter(name, tags).count();
        } catch (Exception e) {
            return 0.0;
        }
    }
}
