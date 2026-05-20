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
import com.firstclub.membership.repository.SubscriptionRepository;
import com.firstclub.payments.dto.PaymentIntentDTO;
import com.firstclub.payments.model.PaymentIntentStatus;
import com.firstclub.payments.service.PaymentIntentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P3 — Observability, Metrics, Alerting & Traceability Hardening.
 *
 * <p>Uses a real {@link SimpleMeterRegistry} and real {@link DunningMetrics} instance
 * (not mocked) so counter assertions reflect actual Micrometer state.
 *
 * <h3>Invariants verified</h3>
 * <ul>
 *   <li>Gateway counters increment exactly once per live gateway call; never on replay paths.</li>
 *   <li>Attempt counters increment after Phase C commits regardless of gateway path taken.</li>
 *   <li>MDC keys are populated during Phase B (gateway call) and cleared after each attempt.</li>
 *   <li>{@code executionId} in MDC matches the {@code executionId} persisted in the execution log.</li>
 *   <li>Alert thresholds trigger at the correct counts and emit {@code dunning_alert_total}.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("P3 — DunningObservabilityTest")
class DunningObservabilityTest {

    // Real registry + real metrics — counter/timer/gauge state is observable.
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
    @Mock private DunningGatewayCircuitBreaker  dunningGatewayCircuitBreaker;
    @Mock private DunningThrottleController     dunningThrottleController;
    @Mock private DunningRetryBudget            dunningRetryBudget;
    @Mock private DunningAlertService           dunningAlertService;
    @Mock private DunningSLOMonitor             dunningSloMonitor;

    private DunningService dunningService;

    private static final Long   ATTEMPT_ID = 1L;
    private static final Long   SUB_ID     = 10L;
    private static final Long   INV_ID     = 20L;
    private static final Long   PI_ID      = 300L;
    private static final String IDEM_KEY   = "dunning:v1:1:300";

    private DunningAttempt   attempt;
    private Subscription     sub;
    private Invoice          invoice;
    private PaymentIntentDTO pi;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        dunningMetrics = new DunningMetrics(meterRegistry);

        dunningService = new DunningService(
                dunningAttemptRepository, executionLogRepository,
                subscriptionRepository, invoiceRepository,
                invoiceService, paymentIntentService,
                paymentGatewayPort, transactionManager, dunningMetrics,
                dunningGatewayCircuitBreaker,
                dunningThrottleController, dunningRetryBudget,
                dunningAlertService, dunningSloMonitor);

        // CB delegates to the underlying port mock so metric assertions stay accurate
        lenient().when(dunningGatewayCircuitBreaker.charge(any(), any()))
                .thenAnswer(inv -> paymentGatewayPort.charge(inv.getArgument(0), inv.getArgument(1)));
        lenient().when(transactionManager.getTransaction(any()))
                .thenReturn(mock(TransactionStatus.class));
        // P5 defaults — NORMAL mode, budget always available, no throttle effects
        lenient().when(dunningThrottleController.currentMode()).thenReturn(DunningOperationalMode.NORMAL);
        lenient().when(dunningThrottleController.effectiveBatchSize(any())).thenReturn(100);
        lenient().when(dunningThrottleController.recentFailureRate()).thenReturn(0.0);
        lenient().when(dunningRetryBudget.tryConsumeRetryBudget()).thenReturn(true);
        lenient().when(dunningRetryBudget.isPerAttemptCapExceeded(anyInt())).thenReturn(false);
        lenient().when(executionLogRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dunningAttemptRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(subscriptionRepository.save(any()))
                .thenAnswer(inv -> inv.getArgument(0));

        attempt = DunningAttempt.builder()
                .id(ATTEMPT_ID).subscriptionId(SUB_ID).invoiceId(INV_ID)
                .attemptNumber(1).status(DunningStatus.SCHEDULED).build();
        sub = Subscription.builder()
                .id(SUB_ID).status(SubscriptionStatus.PAST_DUE)
                .startDate(LocalDateTime.now().minusMonths(1))
                .endDate(LocalDateTime.now())
                .nextBillingDate(LocalDateTime.now()).build();
        invoice = Invoice.builder()
                .id(INV_ID).userId(1L).subscriptionId(SUB_ID)
                .status(InvoiceStatus.OPEN).currency("INR")
                .totalAmount(new BigDecimal("299.00"))
                .dueDate(LocalDateTime.now()).build();
        pi = PaymentIntentDTO.builder()
                .id(PI_ID).invoiceId(INV_ID)
                .amount(new BigDecimal("299.00")).currency("INR")
                .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
                .clientSecret("cs_obs_test").build();

        lenient().when(dunningAttemptRepository.findById(ATTEMPT_ID))
                .thenReturn(Optional.of(attempt));
        lenient().when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                .thenReturn(List.of(attempt));
        lenient().when(subscriptionRepository.findAllById(any()))
                .thenReturn(List.of(sub));
        lenient().when(subscriptionRepository.findById(SUB_ID))
                .thenReturn(Optional.of(sub));
        lenient().when(invoiceRepository.findAllById(any()))
                .thenReturn(List.of(invoice));
        lenient().when(invoiceRepository.findById(INV_ID))
                .thenReturn(Optional.of(invoice));
        lenient().when(paymentIntentService.createForInvoice(any(), any(), any()))
                .thenReturn(pi);
        lenient().when(executionLogRepository.findByIdempotencyKey(IDEM_KEY))
                .thenReturn(Optional.empty());
        lenient().when(executionLogRepository.findByAttemptId(ATTEMPT_ID))
                .thenReturn(List.of());
        lenient().when(dunningAttemptRepository.countBySubscriptionIdAndStatus(any(), any()))
                .thenReturn(1L);
        lenient().when(dunningAttemptRepository.findBySubscriptionIdAndStatusIn(any(), any()))
                .thenReturn(List.of());
        lenient().when(dunningAttemptRepository.findBySubscriptionIdAndStatus(any(), any()))
                .thenReturn(List.of());
        lenient().when(dunningAttemptRepository.findLeaseExpiredV1Attempts(any()))
                .thenReturn(List.of());
    }

    // ── Metric emission correctness ───────────────────────────────────────────

    @Nested
    @DisplayName("Metric emission correctness")
    class MetricEmission {

        @Test
        @DisplayName("happy path: gateway success increments correct counters exactly once")
        void happyPath_gatewaySuccess_countersIncrementExactlyOnce() {
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);

            dunningService.processDueAttempts();

            assertThat(counter("dunning_gateway_success_total")).isEqualTo(1.0);
            assertThat(counter("dunning_gateway_failure_total")).isEqualTo(0.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(1.0);
            assertThat(counter("dunning_attempt_failed_total")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("gateway decline: failure counter tagged 'declined', not success")
        void gatewayDecline_failureCounterIncremented() {
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.FAILED);

            dunningService.processDueAttempts();

            assertThat(counter("dunning_gateway_failure_total", "reason", "declined")).isEqualTo(1.0);
            assertThat(counter("dunning_gateway_success_total")).isEqualTo(0.0);
            assertThat(counter("dunning_attempt_failed_total", "reason", "gateway_declined")).isEqualTo(1.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("gateway exception: failure counter tagged 'exception'")
        void gatewayException_exceptionFailureCounterIncremented() {
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenThrow(new RuntimeException("gateway unavailable"));

            dunningService.processDueAttempts();

            assertThat(counter("dunning_gateway_failure_total", "reason", "exception")).isEqualTo(1.0);
            assertThat(counter("dunning_gateway_success_total")).isEqualTo(0.0);
        }

        @Test
        @DisplayName("replay path: execution log SUCCESS → gateway NOT called, no double-count")
        void replayPath_cachedSuccess_gatewayNotCalled_noDoubleCount() {
            DunningExecutionLog successLog = execLog(ExecutionState.SUCCESS);
            when(executionLogRepository.findByIdempotencyKey(IDEM_KEY))
                    .thenReturn(Optional.of(successLog));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(any(), any());
            assertThat(counter("dunning_gateway_success_total")).isEqualTo(0.0);
            assertThat(counter("dunning_gateway_failure_total")).isEqualTo(0.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("replay path: execution log FAILED → gateway NOT called, attempt counted")
        void replayPath_cachedFailed_gatewayNotCalled() {
            DunningExecutionLog failedLog = execLog(ExecutionState.FAILED);
            when(executionLogRepository.findByIdempotencyKey(IDEM_KEY))
                    .thenReturn(Optional.of(failedLog));

            dunningService.processDueAttempts();

            verify(paymentGatewayPort, never()).charge(any(), any());
            assertThat(counter("dunning_gateway_failure_total")).isEqualTo(0.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(1.0);
            assertThat(counter("dunning_attempt_failed_total", "reason", "gateway_declined")).isEqualTo(1.0);
        }

        @Test
        @DisplayName("Phase A skip: no counters incremented, gateway not called")
        void phaseASkip_noCountersIncremented() {
            attempt.setStatus(DunningStatus.FAILED);

            dunningService.processDueAttempts();

            assertThat(counter("dunning_gateway_success_total")).isEqualTo(0.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(0.0);
            verify(paymentGatewayPort, never()).charge(any(), any());
        }

        @Test
        @DisplayName("two attempts processed: counters reflect combined totals, no cross-contamination")
        void twoAttempts_countersAccumulate() {
            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(2L).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .attemptNumber(2).status(DunningStatus.SCHEDULED).build();
            PaymentIntentDTO pi2 = PaymentIntentDTO.builder()
                    .id(400L).invoiceId(INV_ID)
                    .amount(new BigDecimal("299.00")).currency("INR")
                    .status(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
                    .clientSecret("cs_2").build();

            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(attempt, attempt2));
            lenient().when(dunningAttemptRepository.findById(2L))
                    .thenReturn(Optional.of(attempt2));
            lenient().when(paymentIntentService.createForInvoice(any(), any(), any()))
                    .thenReturn(pi).thenReturn(pi2);

            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY)))
                    .thenReturn(ChargeOutcome.SUCCESS);
            when(paymentGatewayPort.charge(eq(400L), eq("dunning:v1:2:400")))
                    .thenReturn(ChargeOutcome.FAILED);
            when(executionLogRepository.findByIdempotencyKey(any()))
                    .thenReturn(Optional.empty());

            dunningService.processDueAttempts();

            assertThat(counter("dunning_gateway_success_total")).isEqualTo(1.0);
            assertThat(counter("dunning_gateway_failure_total", "reason", "declined")).isEqualTo(1.0);
            assertThat(counter("dunning_attempt_processed_total")).isEqualTo(2.0);
            assertThat(counter("dunning_attempt_failed_total", "reason", "gateway_declined")).isEqualTo(1.0);
        }
    }

    // ── MDC lifecycle ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("MDC lifecycle")
    class MdcLifecycle {

        @Test
        @DisplayName("MDC keys present during gateway call, cleared after attempt completes")
        void mdcPresentDuringGateway_clearedAfterAttempt() {
            Map<String, String> capturedMdc = new HashMap<>();
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY))).thenAnswer(inv -> {
                Map<String, String> ctx = MDC.getCopyOfContextMap();
                if (ctx != null) capturedMdc.putAll(ctx);
                return ChargeOutcome.SUCCESS;
            });

            dunningService.processDueAttempts();

            assertThat(capturedMdc).containsKey(DunningService.MDC_ATTEMPT_ID);
            assertThat(capturedMdc).containsKey(DunningService.MDC_EXECUTION_ID);
            assertThat(capturedMdc).containsKey(DunningService.MDC_SUBSCRIPTION_ID);
            assertThat(capturedMdc.get(DunningService.MDC_ATTEMPT_ID))
                    .isEqualTo(String.valueOf(ATTEMPT_ID));

            // All keys cleared after attempt finishes
            assertThat(MDC.get(DunningService.MDC_ATTEMPT_ID)).isNull();
            assertThat(MDC.get(DunningService.MDC_EXECUTION_ID)).isNull();
            assertThat(MDC.get(DunningService.MDC_SUBSCRIPTION_ID)).isNull();
        }

        @Test
        @DisplayName("MDC cleared even when gateway throws")
        void mdcCleared_evenWhenGatewayThrows() {
            when(paymentGatewayPort.charge(any(), any()))
                    .thenThrow(new RuntimeException("boom"));

            dunningService.processDueAttempts();

            assertThat(MDC.get(DunningService.MDC_ATTEMPT_ID)).isNull();
            assertThat(MDC.get(DunningService.MDC_EXECUTION_ID)).isNull();
        }

        @Test
        @DisplayName("MDC does not leak between consecutive attempts in same batch")
        void mdcDoesNotLeakBetweenAttempts() {
            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(2L).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .attemptNumber(2).status(DunningStatus.SCHEDULED).build();
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(attempt, attempt2));
            lenient().when(dunningAttemptRepository.findById(2L))
                    .thenReturn(Optional.of(attempt2));
            when(executionLogRepository.findByIdempotencyKey(any()))
                    .thenReturn(Optional.empty());

            List<String> capturedAttemptIds = new ArrayList<>();
            when(paymentGatewayPort.charge(any(), any())).thenAnswer(inv -> {
                capturedAttemptIds.add(MDC.get(DunningService.MDC_ATTEMPT_ID));
                return ChargeOutcome.FAILED;
            });

            dunningService.processDueAttempts();

            assertThat(capturedAttemptIds).containsExactly("1", "2");
            assertThat(MDC.get(DunningService.MDC_ATTEMPT_ID)).isNull();
        }
    }

    // ── ExecutionId trace propagation ─────────────────────────────────────────

    @Nested
    @DisplayName("ExecutionId trace propagation")
    class ExecutionIdPropagation {

        @Test
        @DisplayName("executionId in MDC during gateway call matches executionId in INITIATED log")
        void executionId_consistentInMdcAndInitiatedLog() {
            AtomicReference<String> mdcExecId = new AtomicReference<>();
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY))).thenAnswer(inv -> {
                mdcExecId.set(MDC.get(DunningService.MDC_EXECUTION_ID));
                return ChargeOutcome.SUCCESS;
            });

            ArgumentCaptor<DunningExecutionLog> logCaptor =
                    ArgumentCaptor.forClass(DunningExecutionLog.class);

            dunningService.processDueAttempts();

            verify(executionLogRepository, atLeastOnce()).save(logCaptor.capture());
            DunningExecutionLog initiatedLog = logCaptor.getAllValues().stream()
                    .filter(l -> l.getState() == ExecutionState.INITIATED)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("No INITIATED log saved"));

            assertThat(mdcExecId.get()).isNotNull();
            assertThat(mdcExecId.get()).isEqualTo(initiatedLog.getExecutionId());
        }

        @Test
        @DisplayName("executionId is a valid UUID format")
        void executionId_isValidUuid() {
            AtomicReference<String> mdcExecId = new AtomicReference<>();
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY))).thenAnswer(inv -> {
                mdcExecId.set(MDC.get(DunningService.MDC_EXECUTION_ID));
                return ChargeOutcome.SUCCESS;
            });

            dunningService.processDueAttempts();

            assertThat(mdcExecId.get()).isNotNull();
            // Validates UUID format — throws if not a valid UUID
            UUID.fromString(mdcExecId.get());
        }

        @Test
        @DisplayName("crash-recovery: existing INITIATED log's executionId propagated to MDC")
        void crashRecovery_existingInitiatedLog_executionIdPropagatedToMdc() {
            attempt.setStatus(DunningStatus.IN_PROGRESS);
            attempt.setPiId(PI_ID);

            String priorRunExecId = "prior-run-exec-" + UUID.randomUUID();
            DunningExecutionLog initiatedLog = DunningExecutionLog.builder()
                    .id(99L).attemptId(ATTEMPT_ID).piId(PI_ID)
                    .idempotencyKey(IDEM_KEY).state(ExecutionState.INITIATED)
                    .executionId(priorRunExecId).build();
            when(executionLogRepository.findByIdempotencyKey(IDEM_KEY))
                    .thenReturn(Optional.of(initiatedLog));

            AtomicReference<String> capturedExecId = new AtomicReference<>();
            when(paymentGatewayPort.charge(eq(PI_ID), eq(IDEM_KEY))).thenAnswer(inv -> {
                capturedExecId.set(MDC.get(DunningService.MDC_EXECUTION_ID));
                return ChargeOutcome.SUCCESS;
            });

            dunningService.processDueAttempts();

            assertThat(capturedExecId.get()).isEqualTo(priorRunExecId);
        }

        @Test
        @DisplayName("each new attempt generates a distinct executionId")
        void distinctExecutionIds_perAttempt() {
            DunningAttempt attempt2 = DunningAttempt.builder()
                    .id(2L).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .attemptNumber(2).status(DunningStatus.SCHEDULED).build();
            when(dunningAttemptRepository.findV1DueForProcessingWithLock(any()))
                    .thenReturn(List.of(attempt, attempt2));
            lenient().when(dunningAttemptRepository.findById(2L))
                    .thenReturn(Optional.of(attempt2));
            when(executionLogRepository.findByIdempotencyKey(any()))
                    .thenReturn(Optional.empty());

            List<String> collectedExecIds = new ArrayList<>();
            when(paymentGatewayPort.charge(any(), any())).thenAnswer(inv -> {
                String id = MDC.get(DunningService.MDC_EXECUTION_ID);
                if (id != null) collectedExecIds.add(id);
                return ChargeOutcome.FAILED;
            });

            dunningService.processDueAttempts();

            assertThat(collectedExecIds).hasSize(2);
            assertThat(collectedExecIds.get(0)).isNotEqualTo(collectedExecIds.get(1));
        }
    }

    // ── Alert service ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Alert service")
    class AlertServiceTests {

        private DunningAlertService alertService;

        @BeforeEach
        void alertSetup() {
            // Alert service uses the same outer-class mocks and real DunningMetrics.
            alertService = new DunningAlertService(
                    executionLogRepository, dunningAttemptRepository, dunningMetrics);
        }

        @Test
        @DisplayName("stuck INITIATED: alert fires when count exceeds threshold")
        void stuckInitiated_alertFiresAtThreshold() {
            List<DunningExecutionLog> stuckLogs = new ArrayList<>();
            for (int i = 0; i < DunningAlertService.STUCK_INITIATED_THRESHOLD + 1; i++) {
                DunningExecutionLog l = DunningExecutionLog.builder()
                        .id((long) i).attemptId((long) i).piId(PI_ID)
                        .idempotencyKey("dunning:v1:" + i + ":" + PI_ID)
                        .state(ExecutionState.INITIATED)
                        .executionId(UUID.randomUUID().toString()).build();
                stuckLogs.add(l);
            }
            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(stuckLogs);

            Optional<DunningAlertService.DunningAlert> alert =
                    alertService.checkStuckInitiated(LocalDateTime.now().minusMinutes(15));

            assertThat(alert).isPresent();
            assertThat(alert.get().alertType())
                    .isEqualTo(DunningAlertService.AlertType.STUCK_INITIATED_LOGS);
            assertThat(alert.get().severity())
                    .isEqualTo(DunningAlertService.AlertSeverity.WARN);
            assertThat(alert.get().entityCount()).isEqualTo(stuckLogs.size());
            assertThat(alert.get().sampleIds()).hasSizeLessThanOrEqualTo(5);
            assertThat(counter("dunning_alert_total",
                    "alert_type", "STUCK_INITIATED_LOGS", "severity", "WARN"))
                    .isGreaterThan(0.0);
        }

        @Test
        @DisplayName("stuck INITIATED: no alert below threshold, gauge still updated")
        void stuckInitiated_noAlertBelowThreshold_gaugeUpdated() {
            List<DunningExecutionLog> fewLogs = List.of(execLog(ExecutionState.INITIATED));
            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(fewLogs);

            Optional<DunningAlertService.DunningAlert> alert =
                    alertService.checkStuckInitiated(LocalDateTime.now());

            assertThat(alert).isEmpty();
            assertThat(dunningMetrics.getStuckInitiatedCount()).isEqualTo(1L);
            assertThat(counter("dunning_alert_total",
                    "alert_type", "STUCK_INITIATED_LOGS", "severity", "WARN"))
                    .isEqualTo(0.0);
        }

        @Test
        @DisplayName("gateway failure spike: CRITICAL alert fires at threshold")
        void gatewayFailureSpike_criticalAlertFires() {
            int count = DunningAlertService.GATEWAY_FAILURE_THRESHOLD + 5;

            Optional<DunningAlertService.DunningAlert> alert =
                    alertService.checkGatewayFailureSpike(count);

            assertThat(alert).isPresent();
            assertThat(alert.get().severity())
                    .isEqualTo(DunningAlertService.AlertSeverity.CRITICAL);
            assertThat(alert.get().entityCount()).isEqualTo(count);
            assertThat(counter("dunning_alert_total",
                    "alert_type", "GATEWAY_FAILURE_SPIKE", "severity", "CRITICAL"))
                    .isGreaterThan(0.0);
        }

        @Test
        @DisplayName("gateway failure spike: no alert below threshold")
        void gatewayFailureSpike_noAlertBelowThreshold() {
            Optional<DunningAlertService.DunningAlert> alert =
                    alertService.checkGatewayFailureSpike(
                            DunningAlertService.GATEWAY_FAILURE_THRESHOLD - 1);

            assertThat(alert).isEmpty();
        }

        @Test
        @DisplayName("recovery spike: WARN alert fires when threshold exceeded")
        void recoverySpike_warnAlertFires() {
            int count = DunningAlertService.RECOVERY_SPIKE_THRESHOLD + 1;

            Optional<DunningAlertService.DunningAlert> alert =
                    alertService.checkRecoverySpike(count);

            assertThat(alert).isPresent();
            assertThat(alert.get().alertType())
                    .isEqualTo(DunningAlertService.AlertType.RECOVERY_SPIKE);
            assertThat(alert.get().severity())
                    .isEqualTo(DunningAlertService.AlertSeverity.WARN);
        }

        @Test
        @DisplayName("alert increments dunning_alert_total counter with correct tags")
        void alertCounter_hasCorrectTags() {
            alertService.checkGatewayFailureSpike(DunningAlertService.GATEWAY_FAILURE_THRESHOLD + 1);

            assertThat(counter("dunning_alert_total",
                    "alert_type", "GATEWAY_FAILURE_SPIKE", "severity", "CRITICAL"))
                    .isEqualTo(1.0);
            // No STUCK_INITIATED alert was emitted
            assertThat(counter("dunning_alert_total",
                    "alert_type", "STUCK_INITIATED_LOGS", "severity", "WARN"))
                    .isEqualTo(0.0);
        }
    }

    // ── Recovery service metrics ──────────────────────────────────────────────

    @Nested
    @DisplayName("Recovery service reason-code metrics")
    class RecoveryMetrics {

        private DunningRecoveryService recoveryService;

        @BeforeEach
        void recoverySetup() {
            recoveryService = new DunningRecoveryService(
                    dunningAttemptRepository, executionLogRepository,
                    transactionManager, dunningMetrics);
        }

        @Test
        @DisplayName("stale INITIATED resolved: emits stale_initiated_no_fresh_match counter")
        void staleInitiated_resolved_emitsCorrectReasonCode() {
            DunningAttempt inProgressAttempt = DunningAttempt.builder()
                    .id(ATTEMPT_ID).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .status(DunningStatus.IN_PROGRESS).build();
            DunningExecutionLog staleLog = execLog(ExecutionState.INITIATED);

            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(List.of(staleLog));
            when(executionLogRepository.findById(staleLog.getId()))
                    .thenReturn(Optional.of(staleLog));
            when(dunningAttemptRepository.findById(ATTEMPT_ID))
                    .thenReturn(Optional.of(inProgressAttempt));
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of());

            recoveryService.recoverAll();

            assertThat(counter("dunning_recovery_log_fixed_total",
                    "reason", DunningRecoveryService.REASON_STALE_INITIATED_NO_FRESH_MATCH))
                    .isEqualTo(1.0);
            assertThat(counter("dunning_recovery_attempt_reset_total",
                    "reason", DunningRecoveryService.REASON_STALE_INITIATED_NO_FRESH_MATCH))
                    .isEqualTo(1.0);
        }

        @Test
        @DisplayName("already-resolved log: emits skipped_already_resolved counter")
        void alreadyResolvedLog_emitsSkippedReasonCode() {
            DunningExecutionLog successLog = execLog(ExecutionState.SUCCESS);

            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(List.of(successLog));
            // Re-load shows SUCCESS — already resolved by a live node
            when(executionLogRepository.findById(successLog.getId()))
                    .thenReturn(Optional.of(successLog));
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of());

            recoveryService.recoverAll();

            assertThat(counter("dunning_recovery_log_fixed_total",
                    "reason", DunningRecoveryService.REASON_SKIPPED_ALREADY_RESOLVED))
                    .isEqualTo(1.0);
        }

        @Test
        @DisplayName("stale IN_PROGRESS no log: emits stale_in_progress_no_log counter")
        void staleInProgress_noLog_emitsCorrectReasonCode() {
            DunningAttempt staleAttempt = DunningAttempt.builder()
                    .id(ATTEMPT_ID).subscriptionId(SUB_ID).invoiceId(INV_ID)
                    .status(DunningStatus.IN_PROGRESS).piId(null).build();

            when(executionLogRepository.findByStateAndUpdatedAtBefore(any(), any()))
                    .thenReturn(List.of());
            when(dunningAttemptRepository.findStaleInProgressV1Attempts(any()))
                    .thenReturn(List.of(staleAttempt));
            when(executionLogRepository.findByAttemptId(ATTEMPT_ID))
                    .thenReturn(List.of());
            when(dunningAttemptRepository.findById(ATTEMPT_ID))
                    .thenReturn(Optional.of(staleAttempt));

            recoveryService.recoverAll();

            assertThat(counter("dunning_recovery_attempt_reset_total",
                    "reason", DunningRecoveryService.REASON_STALE_IN_PROGRESS_NO_LOG))
                    .isEqualTo(1.0);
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

    private DunningExecutionLog execLog(ExecutionState state) {
        return DunningExecutionLog.builder()
                .id(1L).attemptId(ATTEMPT_ID).piId(PI_ID)
                .idempotencyKey(IDEM_KEY).state(state)
                .executionId(UUID.randomUUID().toString())
                .build();
    }
}
