package com.firstclub.payments.recovery;

import com.firstclub.payments.entity.PaymentAttempt;
import com.firstclub.payments.entity.PaymentAttemptStatus;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.gateway.GatewayResult;
import com.firstclub.payments.gateway.GatewayStatusResolver;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.firstclub.payments.repository.PaymentAttemptRepository;
import com.firstclub.payments.repository.PaymentIntentV2Repository;
import com.firstclub.payments.service.PaymentAttemptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;


import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3B unit tests for {@link PaymentOutcomeReconciler#reconcileById} and
 * {@link PaymentOutcomeReconciler#recoverAll}.
 *
 * <p>Verifies:
 * <ul>
 *   <li>Non-UNKNOWN attempts are skipped without touching gateway.</li>
 *   <li>{@code reconcileById} loads a fresh entity (Phase A) before calling gateway (Phase B).</li>
 *   <li>Gateway exceptions in Phase B do not produce a DB write — will retry next run.</li>
 *   <li>{@code recoverAll} processes all IDs in the bounded page and swallows per-item exceptions.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentOutcomeReconciler — Phase 3B")
class PaymentOutcomeReconcilerPhase3BTest {

    @Mock private GatewayStatusResolver     gatewayStatusResolver;
    @Mock private PaymentAttemptService     paymentAttemptService;
    @Mock private PaymentAttemptRepository  paymentAttemptRepository;
    @Mock private PaymentIntentV2Repository paymentIntentV2Repository;
    @Mock private PlatformTransactionManager transactionManager;

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    private UnknownOutcomeRecoveryMetrics recoveryMetrics;
    private PaymentOutcomeReconciler reconciler;

    @BeforeEach
    void setUp() {
        recoveryMetrics = new UnknownOutcomeRecoveryMetrics(meterRegistry);
        recoveryMetrics.init();
        reconciler = new PaymentOutcomeReconciler(
                gatewayStatusResolver, paymentAttemptService,
                paymentAttemptRepository, paymentIntentV2Repository,
                transactionManager, meterRegistry, recoveryMetrics);
        // Make TransactionTemplate usable without a real DataSource
        TransactionStatus ts = new SimpleTransactionStatus();
        when(transactionManager.getTransaction(any())).thenReturn(ts);
        reconciler.initTx();
    }

    // ── reconcileById ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("reconcileById")
    class ReconcileById {

        @Test
        @DisplayName("attemptNotFound_skipsGatewayCall")
        void reconcileById_notFound_skipsGateway() {
            when(paymentAttemptRepository.findById(99L)).thenReturn(Optional.empty());

            reconciler.reconcileById(99L);

            verify(gatewayStatusResolver, never()).resolveStatus(any());
        }

        @Test
        @DisplayName("attemptAlreadyResolved_skipsGatewayCall")
        void reconcileById_nonUnknownStatus_skipsGateway() {
            PaymentAttempt attempt = buildAttempt(1L, PaymentAttemptStatus.SUCCEEDED);
            when(paymentAttemptRepository.findById(1L)).thenReturn(Optional.of(attempt));

            reconciler.reconcileById(1L);

            verify(gatewayStatusResolver, never()).resolveStatus(any());
        }

        @Test
        @DisplayName("gatewayThrows_doesNotPersistOutcome_willRetryNextRun")
        void reconcileById_gatewayThrows_noDbWrite() {
            PaymentAttempt attempt = buildAttempt(5L, PaymentAttemptStatus.UNKNOWN);
            when(paymentAttemptRepository.findById(5L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenThrow(new RuntimeException("gateway timeout"));

            // Should swallow the gateway exception
            reconciler.reconcileById(5L);

            verify(paymentAttemptService, never()).markSucceeded(anyLong(), anyLong(), any(), any());
            verify(paymentAttemptService, never()).markFailed(anyLong(), anyLong(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("gatewaySucceeded_delegatesMarkSucceeded")
        void reconcileById_gatewaySucceeded_marksSucceeded() {
            PaymentAttempt attempt = buildAttempt(7L, PaymentAttemptStatus.UNKNOWN);
            PaymentIntentV2 intent = new PaymentIntentV2();
            setField(intent, "id", 70L);
            setField(attempt, "paymentIntent", intent);

            when(paymentAttemptRepository.findById(7L)).thenReturn(Optional.of(attempt));
            when(gatewayStatusResolver.resolveStatus(any()))
                    .thenReturn(GatewayResult.succeeded("txn-001", "200", 150L));
            when(paymentIntentV2Repository.findById(70L)).thenReturn(Optional.of(intent));

            reconciler.reconcileById(7L);

            verify(paymentAttemptService).markSucceeded(eq(7L), eq(70L), any(), any());
        }
    }

    // ── recoverAll ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("recoverAll")
    class RecoverAll {

        @Test
        @DisplayName("noStaleAttempts_doesNothing")
        void recoverAll_emptyPage_doesNothing() {
            when(paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(any(), any(), any(Pageable.class)))
                    .thenReturn(List.of());

            reconciler.recoverAll(LocalDateTime.now().minusMinutes(2));

            verify(gatewayStatusResolver, never()).resolveStatus(any());
        }

        @Test
        @DisplayName("multipleIds_loadsEachFresh")
        void recoverAll_hasIds_loadsEachAttemptByIdSeparately() {
            when(paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(any(), any(), any(Pageable.class)))
                    .thenReturn(List.of(10L, 20L, 30L));

            // All return empty for simplicity (skipped — not found)
            when(paymentAttemptRepository.findById(anyLong())).thenReturn(Optional.empty());

            reconciler.recoverAll(LocalDateTime.now().minusMinutes(2));

            verify(paymentAttemptRepository, times(3)).findById(anyLong());
        }

        @Test
        @DisplayName("oneItemThrows_batchContinuesToNextId")
        void recoverAll_oneItemFails_doesNotAbortBatch() {
            when(paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(any(), any(), any(Pageable.class)))
                    .thenReturn(List.of(1L, 2L, 3L));

            when(paymentAttemptRepository.findById(1L))
                    .thenThrow(new RuntimeException("db hiccup"));
            when(paymentAttemptRepository.findById(2L)).thenReturn(Optional.empty());
            when(paymentAttemptRepository.findById(3L)).thenReturn(Optional.empty());

            // Should not propagate any exception
            reconciler.recoverAll(LocalDateTime.now().minusMinutes(2));

            verify(paymentAttemptRepository).findById(1L);
            verify(paymentAttemptRepository).findById(2L);
            verify(paymentAttemptRepository).findById(3L);
        }

        @Test
        @DisplayName("batchBoundedAt50Items")
        void recoverAll_usesPageSizeOf50() {
            when(paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(any(), any(), any(Pageable.class)))
                    .thenReturn(List.of());

            reconciler.recoverAll(LocalDateTime.now().minusMinutes(2));

            ArgumentCaptor<Pageable> pageCaptor = ArgumentCaptor.forClass(Pageable.class);
            verify(paymentAttemptRepository).findIdsByStatusAndStartedAtBefore(any(), any(), pageCaptor.capture());
            assertThat(pageCaptor.getValue().getPageSize()).isEqualTo(50);
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private static PaymentAttempt buildAttempt(Long id, PaymentAttemptStatus status) {
        PaymentIntentV2 intent = new PaymentIntentV2();
        setField(intent, "id", id * 10L);
        PaymentAttempt a = PaymentAttempt.builder()
                .paymentIntent(intent).attemptNumber(1).gatewayName("TEST").build();
        a.setStatus(status);
        setField(a, "id", id);
        return a;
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
