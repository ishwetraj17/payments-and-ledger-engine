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
import com.firstclub.platform.observability.PaymentObservations;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.annotation.PostConstruct;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Resolves payment attempts that ended in an UNKNOWN outcome (e.g. gateway timeout).
 *
 * <h3>Contract</h3>
 * <ul>
 *   <li>Each {@link #reconcile} call is wrapped in its own {@code REQUIRES_NEW} transaction
 *       so a failure on one attempt does not roll back others in the same batch.</li>
 *   <li>After marking an attempt SUCCEEDED the {@code lastSuccessfulAttemptId} on the parent
 *       intent is updated and the intent is driven to SUCCEEDED.</li>
 *   <li>The single-success invariant is enforced by
 *       {@link PaymentAttemptService#markSucceeded}; a second call for the same intent will
 *       throw {@code PaymentIntentException.alreadySucceeded}.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentOutcomeReconciler {

    private static final int RECOVERY_BATCH_LIMIT = 50;

    private final GatewayStatusResolver           gatewayStatusResolver;
    private final PaymentAttemptService           paymentAttemptService;
    private final PaymentAttemptRepository        paymentAttemptRepository;
    private final PaymentIntentV2Repository       paymentIntentV2Repository;
    private final PlatformTransactionManager      transactionManager;
    private final MeterRegistry                   meterRegistry;
    private final UnknownOutcomeRecoveryMetrics   recoveryMetrics;

    @Nullable
    @Autowired(required = false)
    private PaymentObservations paymentObservations;

    private TransactionTemplate readTx;
    private TransactionTemplate requiresNewTx;

    @PostConstruct
    void initTx() {
        readTx = new TransactionTemplate(transactionManager);
        readTx.setReadOnly(true);
        requiresNewTx = new TransactionTemplate(transactionManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Attempt to resolve a single UNKNOWN attempt by querying the gateway.
     *
     * <p>Runs in its own transaction ({@code REQUIRES_NEW}) so scheduler-level failures
     * on neighbouring attempts do not roll this one back.</p>
     *
     * <p>Resolution outcomes:</p>
     * <ul>
     *   <li><b>Gateway says SUCCEEDED</b> → attempt marked SUCCEEDED; intent driven
     *       to SUCCEEDED and {@code lastSuccessfulAttemptId} set.</li>
     *   <li><b>Gateway says FAILED</b> → attempt marked FAILED; intent left for
     *       retry or manual intervention.</li>
     *   <li><b>Gateway still UNKNOWN / TIMEOUT</b> → attempt marked RECONCILED
     *       (manual review state); intent {@code reconciliationState} set to
     *       {@code "REQUIRES_MANUAL_REVIEW"}.</li>
     * </ul>
     *
     * @param attempt a UNKNOWN-status {@link PaymentAttempt}
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void reconcile(PaymentAttempt attempt) {
        if (attempt.getStatus() != PaymentAttemptStatus.UNKNOWN) {
            log.debug("Skipping reconcile for attempt {} — status is {}",
                    attempt.getId(), attempt.getStatus());
            return;
        }

        Long intentId = attempt.getPaymentIntent().getId();
        log.info("Reconciling UNKNOWN attempt {} for intent {}", attempt.getId(), intentId);

        Observation obs = paymentObservations != null
                ? paymentObservations.reconResolve(intentId).start()
                : Observation.NOOP.start();
        GatewayResult resolved;
        try {
            resolved = gatewayStatusResolver.resolveStatus(attempt);
        } catch (Exception e) {
            obs.error(e);
            obs.stop();
            throw e;
        }

        try {
            if (resolved.isSucceeded()) {
                paymentAttemptService.markSucceeded(
                        attempt.getId(), intentId, resolved.responseCode(), resolved.latencyMs());

                paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                    intent.setLastSuccessfulAttemptId(attempt.getId());
                    intent.setStatus(PaymentIntentStatusV2.SUCCEEDED);
                    intent.setReconciliationState("RECONCILED_SUCCESS");
                    paymentIntentV2Repository.save(intent);
                });

                log.info("Reconciled attempt {} SUCCEEDED for intent {}", attempt.getId(), intentId);

            } else if (resolved.isFailed()) {
                paymentAttemptService.markFailed(
                        attempt.getId(), intentId,
                        resolved.responseCode(), resolved.responseMessage(),
                        resolved.failureCategory() != null
                                ? resolved.failureCategory()
                                : FailureCategory.GATEWAY_ERROR,
                        /* retriable */ false,
                        resolved.latencyMs());

                paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                    intent.setReconciliationState("RECONCILED_FAILED");
                    paymentIntentV2Repository.save(intent);
                });

                log.info("Reconciled attempt {} FAILED for intent {}", attempt.getId(), intentId);

            } else {
                // Still UNKNOWN / TIMEOUT after polling — mark RECONCILED for manual review
                markReconciled(attempt);

                paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                    intent.setReconciliationState("REQUIRES_MANUAL_REVIEW");
                    paymentIntentV2Repository.save(intent);
                });

                log.warn("Attempt {} for intent {} could not be resolved — marked RECONCILED (manual review)",
                        attempt.getId(), intentId);
            }
        } finally {
            obs.stop();
        }
    }

    /**
     * Trigger reconciliation for all UNKNOWN attempts on a given intent.
     * Useful when an operator manually requests reconciliation via the API.
     *
     * @return number of attempts processed
     */
    @Transactional(readOnly = true)
    public int reconcileIntent(Long intentId) {
        List<PaymentAttempt> unknownAttempts =
                paymentAttemptRepository.findByPaymentIntentIdAndStatus(
                        intentId, PaymentAttemptStatus.UNKNOWN);

        log.info("reconcileIntent: {} UNKNOWN attempt(s) found for intent {}",
                unknownAttempts.size(), intentId);

        // Each reconcile runs in REQUIRES_NEW — call individually
        for (PaymentAttempt attempt : unknownAttempts) {
            reconcile(attempt);
        }
        return unknownAttempts.size();
    }

    /**
     * 3-phase reconcile that never holds a DB connection during the gateway call.
     *
     * <ul>
     *   <li>Phase A — short read tx: load attempt by id, validate it is still UNKNOWN.</li>
     *   <li>Phase B — no tx: query the gateway for the definitive outcome.</li>
     *   <li>Phase C — REQUIRES_NEW tx: persist the outcome.</li>
     * </ul>
     *
     * <p>Called by the scheduler via {@link #recoverAll}; the gateway latency is fully
     * outside any JDBC connection lease.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void reconcileById(Long attemptId) {
        // Phase A
        PaymentAttempt attempt = readTx.execute(s ->
                paymentAttemptRepository.findById(attemptId).orElse(null));
        if (attempt == null) {
            log.debug("Attempt {} not found — skipping reconcile", attemptId);
            return;
        }
        if (attempt.getStatus() != PaymentAttemptStatus.UNKNOWN) {
            log.debug("Skipping reconcile for attempt {} — status is {}", attemptId, attempt.getStatus());
            return;
        }

        Long intentId = attempt.getPaymentIntent().getId();
        log.info("Reconciling UNKNOWN attempt {} for intent {}", attemptId, intentId);

        // Phase B — gateway call; no connection held
        GatewayResult resolved;
        try {
            resolved = gatewayStatusResolver.resolveStatus(attempt);
        } catch (Exception ex) {
            log.error("Gateway query failed for attempt {} — will retry on next run: {}", attemptId, ex.getMessage(), ex);
            return;
        }

        // Phase C
        final GatewayResult finalResolved = resolved;
        requiresNewTx.executeWithoutResult(s -> persistReconcileOutcome(attempt, intentId, finalResolved));
    }

    /**
     * Batch entry-point used by {@link GatewayTimeoutRecoveryScheduler}.
     * Loads a bounded set of stale UNKNOWN attempt IDs and calls
     * {@link #reconcileById} for each.  NOT_SUPPORTED means no connection
     * is held between iterations.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void recoverAll(LocalDateTime threshold) {
        List<Long> ids = readTx.execute(s ->
                paymentAttemptRepository.findIdsByStatusAndStartedAtBefore(
                        PaymentAttemptStatus.UNKNOWN, threshold,
                        PageRequest.of(0, RECOVERY_BATCH_LIMIT)));
        if (ids == null || ids.isEmpty()) {
            log.debug("recoverAll: no stale UNKNOWN attempts found");
            return;
        }
        log.info("recoverAll: {} stale UNKNOWN attempt(s) to reconcile", ids.size());
        Timer.Sample batchTimer = recoveryMetrics.startBatchTimer();
        int succeeded = 0;
        int failed = 0;
        for (Long id : ids) {
            try {
                reconcileById(id);
                succeeded++;
            } catch (Exception ex) {
                failed++;
                recoveryMetrics.recordAttemptError();
                log.error("Failed to reconcile attempt {}: {}", id, ex.getMessage(), ex);
            }
        }
        recoveryMetrics.stopBatchTimer(batchTimer);
        meterRegistry.counter("scheduler.batch.items", "scheduler", "gateway-timeout-recovery").increment(succeeded);
        if (failed > 0) {
            meterRegistry.counter("scheduler.batch.errors", "scheduler", "gateway-timeout-recovery").increment(failed);
        }
        log.info("recoverAll complete — reconciled={} errors={}", succeeded, failed);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void persistReconcileOutcome(PaymentAttempt attempt, Long intentId, GatewayResult resolved) {
        if (resolved.isSucceeded()) {
            paymentAttemptService.markSucceeded(
                    attempt.getId(), intentId, resolved.responseCode(), resolved.latencyMs());
            paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                intent.setLastSuccessfulAttemptId(attempt.getId());
                intent.setStatus(PaymentIntentStatusV2.SUCCEEDED);
                intent.setReconciliationState("RECONCILED_SUCCESS");
                paymentIntentV2Repository.save(intent);
            });
            recoveryMetrics.recordSucceeded();
            log.info("Reconciled attempt {} SUCCEEDED for intent {}", attempt.getId(), intentId);
        } else if (resolved.isFailed()) {
            paymentAttemptService.markFailed(
                    attempt.getId(), intentId,
                    resolved.responseCode(), resolved.responseMessage(),
                    resolved.failureCategory() != null
                            ? resolved.failureCategory()
                            : FailureCategory.GATEWAY_ERROR,
                    /* retriable */ false,
                    resolved.latencyMs());
            paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                intent.setReconciliationState("RECONCILED_FAILED");
                paymentIntentV2Repository.save(intent);
            });
            recoveryMetrics.recordFailed();
            log.info("Reconciled attempt {} FAILED for intent {}", attempt.getId(), intentId);
        } else {
            markReconciled(attempt);
            paymentIntentV2Repository.findById(intentId).ifPresent(intent -> {
                intent.setReconciliationState("REQUIRES_MANUAL_REVIEW");
                paymentIntentV2Repository.save(intent);
            });
            recoveryMetrics.recordManualReview();
            log.warn("Attempt {} for intent {} could not be resolved — marked RECONCILED (manual review)",
                    attempt.getId(), intentId);
        }
    }

    private void markReconciled(PaymentAttempt attempt) {
        attempt.setStatus(PaymentAttemptStatus.RECONCILED);
        attempt.setCompletedAt(LocalDateTime.now());
        paymentAttemptRepository.save(attempt);
    }
}
