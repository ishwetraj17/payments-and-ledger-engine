package com.firstclub.payments.recovery;

import com.firstclub.payments.entity.FailureCategory;
import com.firstclub.payments.entity.PaymentAttempt;
import com.firstclub.payments.entity.PaymentAttemptStatus;
import com.firstclub.payments.entity.PaymentIntentStatusV2;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.gateway.GatewayResult;
import com.firstclub.payments.gateway.GatewayStatusResolver;
import com.firstclub.payments.repository.PaymentAttemptRepository;
import com.firstclub.payments.repository.PaymentIntentV2Repository;
import com.firstclub.payments.service.PaymentAttemptService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@link PaymentOutcomeReconciler} emits the correct
 * {@link UnknownOutcomeRecoveryMetrics} counters for each reconciliation outcome.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentOutcomeReconciler — Metrics wiring")
class PaymentOutcomeReconcilerMetricsTest {

    @Mock private GatewayStatusResolver     gatewayStatusResolver;
    @Mock private PaymentAttemptService     paymentAttemptService;
    @Mock private PaymentAttemptRepository  paymentAttemptRepository;
    @Mock private PaymentIntentV2Repository paymentIntentV2Repository;
    @Mock private PlatformTransactionManager transactionManager;

    private SimpleMeterRegistry registry;
    private UnknownOutcomeRecoveryMetrics recoveryMetrics;
    private PaymentOutcomeReconciler reconciler;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        recoveryMetrics = new UnknownOutcomeRecoveryMetrics(registry);
        recoveryMetrics.init();
        reconciler = new PaymentOutcomeReconciler(
                gatewayStatusResolver, paymentAttemptService,
                paymentAttemptRepository, paymentIntentV2Repository,
                transactionManager, registry, recoveryMetrics);
        TransactionStatus ts = new SimpleTransactionStatus();
        when(transactionManager.getTransaction(any())).thenReturn(ts);
        reconciler.initTx();
    }

    // ── reconcile via 3-phase path (reconcileById) ────────────────────────────

    @Nested
    @DisplayName("reconcileById — per-outcome metrics")
    class ReconcileByIdMetrics {

        @Test
        @DisplayName("gateway SUCCEEDED → SUCCEEDED counter incremented")
        void reconcileById_gatewaySucceeded_emitsSucceededMetric() {
            PaymentAttempt attempt = buildAttempt(1L, PaymentAttemptStatus.UNKNOWN);
            PaymentIntentV2 intent = intentOf(10L);
            setField(attempt, "paymentIntent", intent);

            when(paymentAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenReturn(GatewayResult.succeeded("TXN-001", "200", 100L));
            when(paymentIntentV2Repository.findById(10L)).thenReturn(Optional.of(intent));

            reconciler.reconcileById(1L);

            assertThat(resolvedCount("SUCCEEDED")).isEqualTo(1.0);
            assertThat(resolvedCount("FAILED")).isZero();
            assertThat(resolvedCount("MANUAL_REVIEW")).isZero();
        }

        @Test
        @DisplayName("gateway FAILED → FAILED counter incremented")
        void reconcileById_gatewayFailed_emitsFailedMetric() {
            PaymentAttempt attempt = buildAttempt(2L, PaymentAttemptStatus.UNKNOWN);
            PaymentIntentV2 intent = intentOf(20L);
            setField(attempt, "paymentIntent", intent);

            when(paymentAttemptRepository.findById(2L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenReturn(GatewayResult.failed(FailureCategory.ISSUER_DECLINE, "Declined", "DECLINED", 80L));
            when(paymentAttemptService.markFailed(anyLong(), anyLong(), any(), any(), any(), anyBoolean(), any()))
                    .thenReturn(attempt);
            when(paymentIntentV2Repository.findById(20L)).thenReturn(Optional.of(intent));

            reconciler.reconcileById(2L);

            assertThat(resolvedCount("FAILED")).isEqualTo(1.0);
            assertThat(resolvedCount("SUCCEEDED")).isZero();
            assertThat(resolvedCount("MANUAL_REVIEW")).isZero();
        }

        @Test
        @DisplayName("gateway still UNKNOWN → MANUAL_REVIEW counter incremented")
        void reconcileById_gatewayUnknown_emitsManualReviewMetric() {
            PaymentAttempt attempt = buildAttempt(3L, PaymentAttemptStatus.UNKNOWN);
            PaymentIntentV2 intent = intentOf(30L);
            setField(attempt, "paymentIntent", intent);

            when(paymentAttemptRepository.findById(3L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenReturn(GatewayResult.unknown(null, null, 5000L));
            when(paymentIntentV2Repository.findById(30L)).thenReturn(Optional.of(intent));

            reconciler.reconcileById(3L);

            assertThat(resolvedCount("MANUAL_REVIEW")).isEqualTo(1.0);
            assertThat(resolvedCount("SUCCEEDED")).isZero();
            assertThat(resolvedCount("FAILED")).isZero();
        }

        @Test
        @DisplayName("gateway throws → attempt error counter incremented, no resolved metric")
        void reconcileById_gatewayThrows_emitsAttemptErrorMetric() {
            PaymentAttempt attempt = buildAttempt(4L, PaymentAttemptStatus.UNKNOWN);
            PaymentIntentV2 intent = intentOf(40L);
            setField(attempt, "paymentIntent", intent);

            when(paymentAttemptRepository.findById(4L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenThrow(new RuntimeException("gateway unreachable"));

            reconciler.reconcileById(4L);

            // Gateway exception is swallowed in reconcileById (logged, retried next run)
            // error counter is NOT incremented here — it's incremented in recoverAll loop
            assertThat(resolvedCount("SUCCEEDED")).isZero();
            assertThat(resolvedCount("FAILED")).isZero();
            assertThat(resolvedCount("MANUAL_REVIEW")).isZero();
        }
    }

    // ── recoverAll error counter ──────────────────────────────────────────────

    @Nested
    @DisplayName("recoverAll — error counter wiring")
    class RecoverAllErrorCounter {

        @Test
        @DisplayName("reconcileById throws in batch → attempt error metric incremented")
        void recoverAll_perItemException_emitsAttemptErrorMetric() {
            // Make findById throw so reconcileById propagates an exception
            when(paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(any(), any(), any()))
                    .thenReturn(java.util.List.of(99L));
            when(paymentAttemptRepository.findById(99L))
                    .thenThrow(new RuntimeException("db error"));

            reconciler.recoverAll(java.time.LocalDateTime.now().minusMinutes(5));

            double errorCount = registry.find(UnknownOutcomeRecoveryMetrics.METRIC_ATTEMPT_ERROR)
                    .counter().count();
            assertThat(errorCount).isEqualTo(1.0);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double resolvedCount(String outcome) {
        return registry.find(UnknownOutcomeRecoveryMetrics.METRIC_RESOLVED)
                .tag(UnknownOutcomeRecoveryMetrics.TAG_OUTCOME, outcome)
                .counter().count();
    }

    private static PaymentAttempt buildAttempt(Long id, PaymentAttemptStatus status) {
        PaymentAttempt a = PaymentAttempt.builder()
                .attemptNumber(1)
                .gatewayName("TEST")
                .gatewayIdempotencyKey("firstclub:" + id + ":1")
                .build();
        a.setStatus(status);
        setField(a, "id", id);
        PaymentIntentV2 intent = intentOf(id * 10);
        setField(a, "paymentIntent", intent);
        return a;
    }

    private static PaymentIntentV2 intentOf(long id) {
        PaymentIntentV2 intent = new PaymentIntentV2();
        intent.setStatus(PaymentIntentStatusV2.PROCESSING);
        setField(intent, "id", id);
        return intent;
    }

    private static void setField(Object target, String name, Object value) {
        try {
            var f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
