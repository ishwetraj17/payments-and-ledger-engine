package com.firstclub.dunning.service.impl;

import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.model.InvoiceStatus;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.billing.service.InvoiceService;
import com.firstclub.dunning.DunningDecision;
import com.firstclub.dunning.DunningDecisionAuditService;
import com.firstclub.dunning.classification.FailureCategory;
import com.firstclub.dunning.classification.FailureCodeClassifier;
import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.entity.DunningAttempt.DunningStatus;
import com.firstclub.dunning.entity.DunningPolicy;
import com.firstclub.dunning.entity.DunningTerminalStatus;
import com.firstclub.dunning.entity.SubscriptionPaymentPreference;
import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeResult;
import com.firstclub.dunning.entity.DunningExecutionLog;
import com.firstclub.dunning.entity.DunningExecutionLog.ExecutionState;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import com.firstclub.dunning.repository.DunningPolicyRepository;
import com.firstclub.dunning.repository.SubscriptionPaymentPreferenceRepository;
import com.firstclub.dunning.service.DunningPolicyService;
import com.firstclub.dunning.service.DunningServiceV2;
import com.firstclub.dunning.strategy.BackupPaymentMethodSelector;
import com.firstclub.dunning.strategy.DunningStrategyService;
import com.firstclub.events.service.DomainEventLog;
import com.firstclub.membership.exception.MembershipException;
import com.firstclub.payments.dto.PaymentIntentDTO;
import com.firstclub.payments.service.PaymentIntentService;
import com.firstclub.dunning.service.GatewayFallbackRouter;
import com.firstclub.platform.observability.PaymentObservations;
import io.micrometer.observation.Observation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.lang.Nullable;
import com.firstclub.subscription.entity.SubscriptionStatusV2;
import com.firstclub.subscription.entity.SubscriptionV2;
import com.firstclub.subscription.repository.SubscriptionV2Repository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * Policy-driven dunning engine (v2).
 *
 * <p>Retry schedule and terminal outcome are driven by a {@link DunningPolicy}
 * rather than hard-coded offsets.  Optionally falls back to a backup payment
 * method when the primary instrument is declined.
 *
 * <h3>Transaction model for {@link #processDueV2Attempts()}</h3>
 * <pre>
 * processDueV2Attempts()  [@Transactional(NOT_SUPPORTED)]
 *   Phase 0 — claim (TransactionTemplate REQUIRED, commits immediately)
 *     SKIP LOCKED → mark attempts IN_PROGRESS → commit (releases row locks)
 *   for each attemptId:
 *     Phase A — TransactionTemplate REQUIRED
 *       guard checks, PI creation (piId persisted), commit
 *     Phase B — no transaction, no JDBC connection
 *       paymentGatewayPort.chargeWithCode(piId)
 *     Phase C — TransactionTemplate REQUIRES_NEW
 *       persist outcome (SUCCESS/FAILED), subscription state, domain events
 * </pre>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DunningServiceV2Impl implements DunningServiceV2 {

    private final DunningAttemptRepository                dunningAttemptRepository;
    private final DunningExecutionLogRepository           executionLogRepository;
    private final DunningPolicyRepository                 dunningPolicyRepository;
    private final SubscriptionPaymentPreferenceRepository preferenceRepository;
    private final SubscriptionV2Repository                subscriptionV2Repository;
    private final InvoiceRepository                       invoiceRepository;
    private final InvoiceService                          invoiceService;
    private final PaymentIntentService                    paymentIntentService;
    private final PaymentGatewayPort                      paymentGatewayPort;
    private final DomainEventLog                          domainEventLog;
    private final DunningPolicyService                    dunningPolicyService;
    private final PlatformTransactionManager              transactionManager;
    private final MeterRegistry                           meterRegistry;

    // ── Phase 16 — failure-code intelligence ─────────────────────────────────
    private final FailureCodeClassifier       failureCodeClassifier;
    private final DunningStrategyService      dunningStrategyService;
    private final BackupPaymentMethodSelector backupSelector;
    private final DunningDecisionAuditService decisionAuditService;

    @Nullable
    @Autowired(required = false)
    private PaymentObservations paymentObservations;

    @Nullable
    @Autowired(required = false)
    private GatewayFallbackRouter gatewayFallbackRouter;

    // Carries committed Phase A state into Phase B and Phase C.
    private record PhaseAResult(Long attemptId, Long piId, Long subscriptionId, Long execLogId) {}

    // ── scheduleAttemptsFromPolicy ────────────────────────────────────────────

    @Override
    @Transactional
    public void scheduleAttemptsFromPolicy(Long subscriptionId, Long invoiceId, Long merchantId) {
        DunningPolicy policy = dunningPolicyService.resolvePolicy(merchantId);
        List<Integer> offsets = dunningPolicyService.parseOffsets(policy.getRetryOffsetsJson());

        LocalDateTime base          = LocalDateTime.now();
        LocalDateTime graceDeadline = base.plusDays(policy.getGraceDays());
        int           limit         = Math.min(offsets.size(), policy.getMaxAttempts());

        int created = 0;
        for (int i = 0; i < limit; i++) {
            LocalDateTime scheduledAt = base.plusMinutes(offsets.get(i));
            if (scheduledAt.isAfter(graceDeadline)) {
                log.debug("Grace window exceeded at offset index {}; stopping schedule for sub {}",
                        i, subscriptionId);
                break;
            }
            DunningAttempt attempt = DunningAttempt.builder()
                    .subscriptionId(subscriptionId)
                    .invoiceId(invoiceId)
                    .attemptNumber(i + 1)
                    .scheduledAt(scheduledAt)
                    .status(DunningStatus.SCHEDULED)
                    .dunningPolicyId(policy.getId())
                    .build();
            dunningAttemptRepository.save(attempt);
            created++;
        }

        domainEventLog.record("DUNNING_V2_SCHEDULED", Map.of(
                "subscriptionId",  subscriptionId,
                "invoiceId",       invoiceId,
                "policyId",        policy.getId(),
                "policyCode",      policy.getPolicyCode(),
                "attemptsCreated", created));

        log.info("Scheduled {} v2 dunning attempts for sub {} (policy='{}')",
                created, subscriptionId, policy.getPolicyCode());
    }

    // ── processDueV2Attempts ──────────────────────────────────────────────────

    /**
     * Picks up due v2 dunning attempts and processes each through a three-phase
     * transaction sequence so that no JDBC connection is held during the gateway call.
     *
     * <p><b>Phase 0 — Claim (short transaction):</b> The SKIP LOCKED query atomically
     * claims up to 50 due attempts and advances their status to {@code IN_PROGRESS}.
     * The transaction commits immediately, releasing the row-level locks.  Other pods
     * cannot re-select these rows because the query filters {@code status = 'SCHEDULED'}.
     *
     * <p><b>Phase A (REQUIRED):</b> Validates state guards, creates or reuses the
     * PaymentIntent (persisting {@code piId} before the gateway call), and commits.
     *
     * <p><b>Phase B (no transaction):</b> Calls the payment gateway.  No JDBC connection
     * is held.  Gateway exceptions are caught and treated as {@code FAILED}.
     *
     * <p><b>Phase C (REQUIRES_NEW):</b> Persists the outcome—subscription state,
     * invoice status, domain events.  A Phase C failure after a gateway {@code SUCCESS}
     * triggers a {@code CRITICAL} log and metric.
     *
     * <p><b>NOT_SUPPORTED</b> suspends the scheduler's ambient transaction so no JDBC
     * connection is held during any phase.  The advisory lock acquired by the scheduler
     * remains held on the parked connection for the full batch duration.
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processDueV2Attempts() {
        List<Long> attemptIds = claimDueAttempts();
        if (attemptIds.isEmpty()) {
            return;
        }
        log.info("Processing {} claimed v2 dunning attempt(s)", attemptIds.size());

        for (Long attemptId : attemptIds) {
            try {
                runSingleAttemptPhases(attemptId);
            } catch (Exception e) {
                // runSingleAttemptPhases handles all per-attempt exceptions internally;
                // this outer catch is a safety net for unexpected programming errors.
                log.error("Unexpected uncaught exception for v2 dunning attempt {}: {}",
                        attemptId, e.getMessage(), e);
            }
        }
    }

    // ── Phase 0 — Claim ───────────────────────────────────────────────────────

    private List<Long> claimDueAttempts() {
        TransactionTemplate txClaim = new TransactionTemplate(transactionManager);
        List<Long> ids = txClaim.execute(status -> {
            List<DunningAttempt> due = dunningAttemptRepository
                    .findDueForProcessingWithSkipLocked(LocalDateTime.now(), 50);
            if (due.isEmpty()) {
                return List.of();
            }
            List<Long> claimed = new ArrayList<>(due.size());
            for (DunningAttempt attempt : due) {
                attempt.setStatus(DunningStatus.IN_PROGRESS);
                dunningAttemptRepository.save(attempt);
                claimed.add(attempt.getId());
            }
            log.info("Claimed {} v2 dunning attempt(s) [SKIP LOCKED → IN_PROGRESS]", claimed.size());
            return claimed;
        });
        return ids != null ? ids : List.of();
    }

    // ── Per-attempt Phase A / B / C ───────────────────────────────────────────

    private void runSingleAttemptPhases(Long attemptId) {
        // Phase A — validate, create PI, commit
        PhaseAResult ctx;
        Observation obsA = paymentObservations != null
                ? paymentObservations.dunningPhaseA(attemptId).start()
                : Observation.NOOP.start();
        try {
            TransactionTemplate txA = new TransactionTemplate(transactionManager);
            ctx = txA.execute(status -> runPhaseA(attemptId));
        } catch (Exception e) {
            obsA.error(e);
            log.error("Phase A failed for v2 dunning attempt {} — attempt remains IN_PROGRESS: {}",
                    attemptId, e.getMessage(), e);
            return; // attempt stays IN_PROGRESS; needs manual recovery via forceRetry
        } finally {
            obsA.stop();
        }
        if (ctx == null) {
            return; // guard failed in Phase A; attempt already marked FAILED
        }

        // Phase B — gateway call; no transaction, no JDBC connection
        Observation obsB = paymentObservations != null
                ? paymentObservations.dunningPhaseB(ctx.attemptId()).start()
                : Observation.NOOP.start();
        ChargeResult chargeResult;
        try {
            chargeResult = runPhaseB(ctx.piId(), ctx.subscriptionId());
        } finally {
            obsB.stop();
        }

        // Phase C — persist outcome in an independent REQUIRES_NEW transaction
        Observation obsC = paymentObservations != null
                ? paymentObservations.dunningPhaseC(ctx.attemptId()).start()
                : Observation.NOOP.start();
        TransactionTemplate txC = new TransactionTemplate(transactionManager);
        txC.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            txC.executeWithoutResult(status -> runPhaseC(ctx, chargeResult));
        } catch (RuntimeException e) {
            obsC.error(e);
            if (chargeResult.isSuccess()) {
                log.error("CRITICAL: dunning v2 Phase C failed after gateway SUCCESS — " +
                                "attempt={} sub={} pi={} — MANUAL INTERVENTION REQUIRED",
                        ctx.attemptId(), ctx.subscriptionId(), ctx.piId(), e);
                meterRegistry.counter("dunning.v2.phase_c.critical",
                        "attempt_id", String.valueOf(ctx.attemptId()),
                        "sub_id",     String.valueOf(ctx.subscriptionId())).increment();
            } else {
                log.error("Phase C failed for v2 dunning attempt={} sub={} gateway=FAILED — " +
                                "attempt remains IN_PROGRESS",
                        ctx.attemptId(), ctx.subscriptionId(), e);
            }
            // Do not rethrow — isolate per-attempt failures; attempt stays IN_PROGRESS
        } finally {
            obsC.stop();
        }
    }

    // ── Phase A ───────────────────────────────────────────────────────────────

    private PhaseAResult runPhaseA(Long attemptId) {
        DunningAttempt attempt = dunningAttemptRepository.findById(attemptId).orElse(null);
        // Idempotency guard: only process attempts we claimed in Phase 0.
        if (attempt == null || attempt.getStatus() != DunningStatus.IN_PROGRESS) {
            log.debug("Skipping Phase A for attempt {} — not IN_PROGRESS (status={})",
                    attemptId, attempt != null ? attempt.getStatus() : "null");
            return null;
        }

        // Load and validate policy
        DunningPolicy policy = dunningPolicyRepository.findById(attempt.getDunningPolicyId())
                .orElse(null);
        if (policy == null) {
            failAttempt(attempt, "Policy not found: " + attempt.getDunningPolicyId());
            return null;
        }

        // Load and validate subscription — must still be PAST_DUE
        SubscriptionV2 sub = subscriptionV2Repository.findById(attempt.getSubscriptionId())
                .orElse(null);
        if (sub == null) {
            failAttempt(attempt, "Subscription not found: " + attempt.getSubscriptionId());
            checkAndApplyTerminalStatus(attempt.getSubscriptionId(), policy.getId());
            return null;
        }
        if (sub.getStatus() != SubscriptionStatusV2.PAST_DUE) {
            attempt.setStatus(DunningStatus.FAILED);
            attempt.setLastError("Subscription not PAST_DUE (status=" + sub.getStatus() + ")");
            dunningAttemptRepository.save(attempt);
            log.debug("Skipping v2 attempt {} — sub {} no longer PAST_DUE", attempt.getId(), sub.getId());
            return null;
        }

        // Load and validate invoice — must still be OPEN
        Invoice invoice = invoiceRepository.findById(attempt.getInvoiceId()).orElse(null);
        if (invoice == null || invoice.getStatus() != InvoiceStatus.OPEN) {
            failAttempt(attempt, "Invoice not OPEN: " + attempt.getInvoiceId());
            checkAndApplyTerminalStatus(attempt.getSubscriptionId(), policy.getId());
            return null;
        }

        // Resolve payment method
        SubscriptionPaymentPreference pref =
                preferenceRepository.findBySubscriptionId(attempt.getSubscriptionId()).orElse(null);
        attempt.setPaymentMethodId(resolvePaymentMethodId(attempt, pref));

        // Create PI — or reuse if Phase A already committed in a prior (crashed) run.
        Long piId;
        if (attempt.getPiId() != null) {
            piId = attempt.getPiId();
            log.debug("Reusing existing PI {} for v2 attempt {}", piId, attemptId);
        } else {
            PaymentIntentDTO pi = paymentIntentService.createForInvoice(
                    invoice.getId(), invoice.getTotalAmount(), invoice.getCurrency());
            piId = pi.getId();
            attempt.setPiId(piId);
        }
        dunningAttemptRepository.save(attempt);

        // Write execution log with state INITIATED before returning control to Phase B.
        // The unique idempotency_key constraint prevents two pods from both submitting
        // a gateway charge for the same attempt+PI pair, even if SKIP LOCKED somehow
        // races.  If the key already exists, Phase A was already committed by another
        // node; treat this as a duplicate and skip.
        String execKey = "dunning:v2:" + attempt.getId() + ":" + piId;
        Long execLogId;
        try {
            DunningExecutionLog execLog = executionLogRepository.save(
                    DunningExecutionLog.builder()
                            .attemptId(attempt.getId())
                            .piId(piId)
                            .idempotencyKey(execKey)
                            .state(ExecutionState.INITIATED)
                            .build());
            execLogId = execLog.getId();
        } catch (DataIntegrityViolationException ex) {
            // Another pod already wrote an INITIATED log for this attempt+PI — skip.
            log.warn("V2 Phase A: duplicate execution log for attempt {} pi {} — skipping [duplicate_submission_guard]",
                    attempt.getId(), piId);
            return null;
        }

        return new PhaseAResult(attempt.getId(), piId, attempt.getSubscriptionId(), execLogId);
    }

    // ── Phase B ───────────────────────────────────────────────────────────────

    private ChargeResult runPhaseB(Long piId, Long subscriptionId) {
        try {
            String idempotencyKey = "dunning:v2:" + subscriptionId + ":" + piId;
            ChargeResult result = gatewayFallbackRouter != null
                    ? gatewayFallbackRouter.chargeWithFallback(piId, idempotencyKey)
                    : paymentGatewayPort.chargeWithCode(piId);
            log.info("Gateway charge for v2 dunning sub={} pi={} → {}",
                    subscriptionId, piId, result.outcome());
            meterRegistry.counter("dunning.v2.gateway.outcome",
                    "outcome", result.outcome().name().toLowerCase()).increment();
            return result;
        } catch (Exception e) {
            log.error("Gateway threw during v2 dunning charge for sub={} pi={} — treating as FAILED",
                    subscriptionId, piId, e);
            meterRegistry.counter("dunning.v2.gateway.outcome", "outcome", "exception").increment();
            return ChargeResult.failed("gateway_exception");
        }
    }

    // ── Phase C ───────────────────────────────────────────────────────────────

    private void runPhaseC(PhaseAResult ctx, ChargeResult chargeResult) {
        DunningAttempt attempt = dunningAttemptRepository.findById(ctx.attemptId()).orElseThrow();

        // Persist raw failure code before branching (mirrors original processSingleV2Attempt)
        if (!chargeResult.isSuccess() && chargeResult.failureCode() != null) {
            attempt.setFailureCode(chargeResult.failureCode());
        }

        // Advance execution log to terminal state — closes the INITIATED window so the
        // recovery service no longer considers this attempt as a crash candidate.
        if (ctx.execLogId() != null) {
            executionLogRepository.findById(ctx.execLogId()).ifPresent(execLog -> {
                execLog.setState(chargeResult.isSuccess() ? ExecutionState.SUCCESS : ExecutionState.FAILED);
                executionLogRepository.save(execLog);
            });
        }

        if (chargeResult.isSuccess()) {
            SubscriptionV2 sub = subscriptionV2Repository.findById(attempt.getSubscriptionId())
                    .orElseThrow();
            Invoice invoice = invoiceRepository.findById(attempt.getInvoiceId()).orElseThrow();
            handleSuccess(attempt, sub, invoice);
        } else {
            DunningPolicy policy = dunningPolicyRepository.findById(attempt.getDunningPolicyId())
                    .orElseThrow();
            SubscriptionPaymentPreference pref = preferenceRepository
                    .findBySubscriptionId(attempt.getSubscriptionId()).orElse(null);
            handleFailureWithIntelligence(attempt, policy, pref, chargeResult.failureCode());
        }
    }

    // ── getAttemptsForSubscription ────────────────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public List<DunningAttempt> getAttemptsForSubscription(Long merchantId, Long subscriptionId) {
        subscriptionV2Repository.findCustomerIdByMerchantIdAndId(merchantId, subscriptionId)
                .orElseThrow(() -> new MembershipException(
                        "Subscription " + subscriptionId + " not found for merchant " + merchantId,
                        "SUBSCRIPTION_NOT_FOUND", HttpStatus.NOT_FOUND));
        return dunningAttemptRepository.findBySubscriptionId(subscriptionId);
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private void handleSuccess(DunningAttempt attempt, SubscriptionV2 sub, Invoice invoice) {
        invoiceService.onPaymentSucceeded(invoice.getId());

        sub.setStatus(SubscriptionStatusV2.ACTIVE);
        subscriptionV2Repository.save(sub);

        attempt.setStatus(DunningStatus.SUCCESS);
        dunningAttemptRepository.save(attempt);

        cancelRemainingV2Attempts(attempt.getSubscriptionId(), attempt.getId());

        domainEventLog.record("DUNNING_V2_SUCCEEDED", Map.of(
                "subscriptionId", attempt.getSubscriptionId(),
                "attemptId",      attempt.getId(),
                "usedBackup",     attempt.isUsedBackupMethod(),
                "pmId",           String.valueOf(attempt.getPaymentMethodId())));

        log.info("V2 dunning attempt {} succeeded for sub {} → ACTIVE",
                attempt.getId(), sub.getId());
    }

    /**
     * Intelligence-aware failure handler (Phase 16).
     *
     * <p>Classifies the gateway failure code, asks the strategy engine for a
     * decision, audits the decision onto the attempt, and then acts:
     * <ul>
     *   <li>{@link DunningDecision#STOP} — cancel remaining attempts, apply terminal status.</li>
     *   <li>{@link DunningDecision#RETRY_WITH_BACKUP} — queue an immediate backup-PM attempt.</li>
     *   <li>{@link DunningDecision#EXHAUSTED} — apply terminal status.</li>
     *   <li>{@link DunningDecision#RETRY} — no special action; scheduled queue proceeds.</li>
     * </ul>
     */
    private void handleFailureWithIntelligence(DunningAttempt attempt, DunningPolicy policy,
                                               SubscriptionPaymentPreference pref,
                                               String failureCode) {
        failAttempt(attempt, "Payment declined: " + failureCode);

        FailureCategory category = failureCodeClassifier.classify(failureCode);
        DunningDecision decision  = dunningStrategyService.decide(attempt, category, policy);

        boolean stoppedEarly = (decision == DunningDecision.STOP);
        String  reason       = buildDecisionReason(decision, category, failureCode);

        decisionAuditService.record(attempt.getId(), decision, reason, category, stoppedEarly);

        switch (decision) {
            case STOP -> {
                cancelRemainingV2Attempts(attempt.getSubscriptionId(), attempt.getId());
                checkAndApplyTerminalStatus(attempt.getSubscriptionId(), policy.getId());
                domainEventLog.record("DUNNING_V2_STOPPED_EARLY", Map.of(
                        "subscriptionId", attempt.getSubscriptionId(),
                        "attemptId",      attempt.getId(),
                        "failureCode",    failureCode != null ? failureCode : "",
                        "category",       category.name()));
                log.warn("V2 dunning stopped early for sub {} — non-retryable code='{}' category={}",
                        attempt.getSubscriptionId(), failureCode, category);
            }
            case RETRY_WITH_BACKUP -> {
                Long backupPmId = backupSelector.findBackup(attempt.getSubscriptionId())
                        .orElse(pref != null ? pref.getBackupPaymentMethodId() : null);
                if (backupPmId != null) {
                    DunningAttempt backupAttempt = DunningAttempt.builder()
                            .subscriptionId(attempt.getSubscriptionId())
                            .invoiceId(attempt.getInvoiceId())
                            .attemptNumber(attempt.getAttemptNumber())
                            .scheduledAt(LocalDateTime.now())
                            .status(DunningStatus.SCHEDULED)
                            .dunningPolicyId(policy.getId())
                            .paymentMethodId(backupPmId)
                            .usedBackupMethod(true)
                            .build();
                    DunningAttempt saved = dunningAttemptRepository.save(backupAttempt);

                    Map<String, Object> evt = new java.util.HashMap<>();
                    evt.put("subscriptionId",   attempt.getSubscriptionId());
                    evt.put("primaryAttemptId", attempt.getId());
                    evt.put("backupPmId",        backupPmId);
                    evt.put("failureCategory",   category.name());
                    if (saved != null && saved.getId() != null) {
                        evt.put("backupAttemptId", saved.getId());
                    }
                    domainEventLog.record("DUNNING_V2_BACKUP_QUEUED", evt);
                    log.info("V2 attempt {} failed ({}); queued backup PM {} via attempt {}",
                            attempt.getId(), category, backupPmId,
                            saved != null ? saved.getId() : "pending");
                } else {
                    checkAndApplyTerminalStatus(attempt.getSubscriptionId(), policy.getId());
                }
            }
            case EXHAUSTED -> checkAndApplyTerminalStatus(attempt.getSubscriptionId(), policy.getId());
            case RETRY -> { /* scheduled queue will process the next attempt */ }
        }
    }

    private String buildDecisionReason(DunningDecision decision, FailureCategory category,
                                       String failureCode) {
        return switch (decision) {
            case STOP              -> "Non-retryable failure: code=" + failureCode + " category=" + category;
            case RETRY_WITH_BACKUP -> "Instrument structurally declined (" + category + "); switching to backup PM";
            case EXHAUSTED         -> "All scheduled dunning attempts exhausted";
            case RETRY             -> "Retryable failure (" + category + "); next scheduled attempt will proceed";
        };
    }

    private Long resolvePaymentMethodId(DunningAttempt attempt, SubscriptionPaymentPreference pref) {
        if (pref == null) return null;
        if (attempt.isUsedBackupMethod() && pref.getBackupPaymentMethodId() != null) {
            return pref.getBackupPaymentMethodId();
        }
        return pref.getPrimaryPaymentMethodId();
    }

    private void checkAndApplyTerminalStatus(Long subscriptionId, Long policyId) {
        // Count both SCHEDULED and IN_PROGRESS to avoid premature termination while
        // another attempt in the same batch is still being processed.
        long remaining = dunningAttemptRepository
                .countBySubscriptionIdAndDunningPolicyIdIsNotNullAndStatusIn(
                        subscriptionId,
                        EnumSet.of(DunningStatus.SCHEDULED, DunningStatus.IN_PROGRESS));
        if (remaining > 0) {
            return;
        }

        subscriptionV2Repository.findById(subscriptionId).ifPresent(sub -> {
            if (sub.getStatus() != SubscriptionStatusV2.PAST_DUE) {
                return;
            }

            DunningTerminalStatus terminalStatus = dunningPolicyRepository.findById(policyId)
                    .map(DunningPolicy::getStatusAfterExhaustion)
                    .orElse(DunningTerminalStatus.SUSPENDED);

            if (terminalStatus == DunningTerminalStatus.CANCELLED) {
                sub.setStatus(SubscriptionStatusV2.CANCELLED);
                sub.setCancelledAt(LocalDateTime.now());
            } else {
                sub.setStatus(SubscriptionStatusV2.SUSPENDED);
            }
            subscriptionV2Repository.save(sub);

            domainEventLog.record("DUNNING_V2_EXHAUSTED", Map.of(
                    "subscriptionId", subscriptionId,
                    "policyId",       policyId,
                    "terminalStatus", terminalStatus.name()));

            log.warn("Sub {} → {} — all v2 dunning attempts exhausted",
                    subscriptionId, terminalStatus);
        });
    }

    private void failAttempt(DunningAttempt attempt, String error) {
        attempt.setStatus(DunningStatus.FAILED);
        attempt.setLastError(error);
        dunningAttemptRepository.save(attempt);
        log.warn("V2 dunning attempt {} failed: {}", attempt.getId(), error);
    }

    private void cancelRemainingV2Attempts(Long subscriptionId, Long succeededAttemptId) {
        // Cancel both SCHEDULED siblings (future attempts) and IN_PROGRESS siblings
        // (other attempts claimed in the same batch that haven't resolved yet).
        dunningAttemptRepository
                .findBySubscriptionIdAndStatusIn(subscriptionId,
                        EnumSet.of(DunningStatus.SCHEDULED, DunningStatus.IN_PROGRESS))
                .stream()
                .filter(a -> a.getDunningPolicyId() != null && !a.getId().equals(succeededAttemptId))
                .forEach(a -> {
                    a.setStatus(DunningStatus.FAILED);
                    a.setLastError("Cancelled — earlier attempt succeeded");
                    dunningAttemptRepository.save(a);
                });
    }

    // ── forceRetry ────────────────────────────────────────────────────────────

    @Override
    @Transactional
    public DunningAttempt forceRetry(Long merchantId, Long attemptId) {
        DunningAttempt source = dunningAttemptRepository.findById(attemptId)
                .orElseThrow(() -> new MembershipException(
                        "Dunning attempt " + attemptId + " not found",
                        "DUNNING_ATTEMPT_NOT_FOUND", HttpStatus.NOT_FOUND));

        subscriptionV2Repository.findCustomerIdByMerchantIdAndId(merchantId, source.getSubscriptionId())
                .orElseThrow(() -> new MembershipException(
                        "Subscription " + source.getSubscriptionId()
                                + " not found for merchant " + merchantId,
                        "SUBSCRIPTION_NOT_FOUND", HttpStatus.NOT_FOUND));

        if (source.getStatus() != DunningStatus.FAILED) {
            throw new MembershipException(
                    "Attempt " + attemptId + " is not in FAILED state (status=" + source.getStatus() + ")",
                    "DUNNING_ATTEMPT_NOT_FAILED", HttpStatus.CONFLICT);
        }

        DunningAttempt retry = DunningAttempt.builder()
                .subscriptionId(source.getSubscriptionId())
                .invoiceId(source.getInvoiceId())
                .attemptNumber(source.getAttemptNumber())
                .scheduledAt(LocalDateTime.now())
                .status(DunningStatus.SCHEDULED)
                .dunningPolicyId(source.getDunningPolicyId())
                .paymentMethodId(source.getPaymentMethodId())
                .usedBackupMethod(source.isUsedBackupMethod())
                .build();

        DunningAttempt saved = dunningAttemptRepository.save(retry);

        domainEventLog.record("DUNNING_V2_FORCE_RETRY", Map.of(
                "merchantId",      merchantId,
                "sourceAttemptId", attemptId,
                "newAttemptId",    saved.getId(),
                "subscriptionId",  source.getSubscriptionId()));

        log.info("Force-retry: new attempt {} created from source {} for sub {}",
                saved.getId(), attemptId, source.getSubscriptionId());
        return saved;
    }
}
