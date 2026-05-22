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
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import com.firstclub.dunning.repository.DunningExecutionLogRepository;
import com.firstclub.membership.entity.Subscription;
import com.firstclub.membership.entity.Subscription.SubscriptionStatus;
import com.firstclub.membership.repository.SubscriptionRepository;
import com.firstclub.payments.dto.PaymentIntentDTO;
import com.firstclub.payments.service.PaymentIntentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Processes legacy (V1) dunning attempts.
 *
 * <h3>Transaction model</h3>
 * <pre>
 * processDueAttempts()  [@Transactional(NOT_SUPPORTED)]
 *   selection tx (REQUIRED, FOR UPDATE SKIP LOCKED) — findV1DueForProcessingWithLock → commit
 *   per chunk (MAX_BATCH_SIZE):
 *     batch-load Subscription + Invoice maps (own read tx each)
 *     for each attempt:
 *       Phase A  (REQUIRED)     — validate, mark IN_PROGRESS, create/reuse PI → commit
 *       Pre-B    (REQUIRES_NEW) — check/create execution-log INITIATED row → commit
 *       Phase B  (no tx)        — paymentGatewayPort.charge(piId, idempotencyKey)
 *       Phase C  (REQUIRES_NEW) — update execution log, persist attempt + sub state → commit
 * </pre>
 *
 * <h3>Distributed safety</h3>
 * <ul>
 *   <li>The PostgreSQL advisory lock in {@code DunningScheduler} (via {@code SchedulerLockService})
 *       prevents two JVM nodes from entering the scheduler simultaneously.</li>
 *   <li>{@link #processingLock} prevents re-entrant execution within a single JVM.</li>
 *   <li>{@code FOR UPDATE SKIP LOCKED} in the selection query adds DB-row-level defense-in-depth:
 *       concurrent callers receive disjoint sets of attempt rows.</li>
 * </ul>
 *
 * <h3>Exactly-once</h3>
 * <p>The {@code dunning_execution_log} row written in Pre-B guarantees exactly-once gateway
 * execution.  If the process crashes after Pre-B but before Phase C, the next scheduler cycle
 * finds the INITIATED row and retries Phase B with the same idempotency key — the gateway
 * deduplicates on its side.
 *
 * <h3>Idempotency</h3>
 * <p>Phase C is idempotent: if the attempt is already in a terminal state ({@code SUCCESS} or
 * {@code FAILED}) when Phase C is re-entered, it returns immediately without re-applying
 * invoice or subscription updates.
 *
 * <h3>Observability (P3)</h3>
 * <p>Every attempt carries an MDC context with {@code dunning.attemptId},
 * {@code dunning.subscriptionId}, {@code dunning.invoiceId}, {@code dunning.phase},
 * and {@code dunning.executionId}.  All MDC keys are cleared in the {@code finally} block
 * so they never leak across threads or retries.  Per-phase latency and gateway counters
 * are emitted via {@link DunningMetrics}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DunningService {

    private static final int MAX_BATCH_SIZE       = 100;
    private static final int LEASE_DURATION_MINUTES = 10;

    // MDC key constants — single source of truth for log correlation
    static final String MDC_ATTEMPT_ID     = "dunning.attemptId";
    static final String MDC_SUBSCRIPTION_ID = "dunning.subscriptionId";
    static final String MDC_INVOICE_ID     = "dunning.invoiceId";
    static final String MDC_PHASE          = "dunning.phase";
    static final String MDC_IDEMPOTENCY_KEY = "dunning.idempotencyKey";
    static final String MDC_EXECUTION_ID   = "dunning.executionId";
    static final String MDC_EXECUTION_LOG_STATE = "dunning.executionLogState";

    private final DunningAttemptRepository      dunningAttemptRepository;
    private final DunningExecutionLogRepository executionLogRepository;
    private final SubscriptionRepository        subscriptionRepository;
    private final InvoiceRepository             invoiceRepository;
    private final InvoiceService                invoiceService;
    private final PaymentIntentService          paymentIntentService;
    private final PaymentGatewayPort            paymentGatewayPort;
    private final PlatformTransactionManager    transactionManager;
    private final DunningMetrics                dunningMetrics;
    private final DunningGatewayCircuitBreaker  dunningGatewayCircuitBreaker;
    private final DunningThrottleController     dunningThrottleController;
    private final DunningRetryBudget            dunningRetryBudget;
    private final DunningAlertService           dunningAlertService;
    private final DunningSLOMonitor             dunningSloMonitor;

    // JVM-level guard: prevents overlapping scheduler runs on the same node.
    private final AtomicBoolean processingLock = new AtomicBoolean(false);

    // Legacy counters — kept for backwards-compatible health-check endpoints.
    // DunningMetrics emits the authoritative Micrometer counters.
    private final AtomicInteger attemptsProcessed = new AtomicInteger(0);
    private final AtomicInteger attemptsFailed    = new AtomicInteger(0);
    private final AtomicInteger gatewaySuccess    = new AtomicInteger(0);
    private final AtomicInteger gatewayFailed     = new AtomicInteger(0);

    private record V1PhaseAResult(Long attemptId, Long piId, Long subId,
                                   String idempotencyKey, int retryCount,
                                   Invoice invoice, String executionId) {}

    private record PreBResult(Optional<ChargeOutcome> cachedOutcome, String executionId) {}

    // ── Metrics getters (legacy API) ──────────────────────────────────────────

    public int getAttemptsProcessed() { return attemptsProcessed.get(); }
    public int getAttemptsFailed()    { return attemptsFailed.get(); }
    public int getGatewaySuccess()    { return gatewaySuccess.get(); }
    public int getGatewayFailed()     { return gatewayFailed.get(); }

    // ── Batch processor ───────────────────────────────────────────────────────

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processDueAttempts() {
        if (!processingLock.compareAndSet(false, true)) {
            log.warn("V1 dunning batch already in progress on this JVM node — skipping");
            return;
        }
        try {
            // P5: determine operational mode before selection — adapts batch size to health signals
            DunningOperationalMode mode = dunningThrottleController.currentMode();
            dunningMetrics.recordOperationalMode(mode.modeCode);

            TransactionTemplate txRequired    = new TransactionTemplate(transactionManager);
            TransactionTemplate txRequiresNew = new TransactionTemplate(transactionManager);
            txRequiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

            // FOR UPDATE SKIP LOCKED: row-level defense-in-depth on top of the advisory lock.
            List<DunningAttempt> allDue = txRequired.execute(status ->
                    dunningAttemptRepository.findV1DueForProcessingWithLock(LocalDateTime.now()));

            if (allDue == null || allDue.isEmpty()) {
                dunningAlertService.evaluateAfterBatch(mode, dunningThrottleController.recentFailureRate());
                dunningSloMonitor.checkSLOs();
                return;
            }

            // P5: SAFE mode — skip new SCHEDULED work; only process crash-recovery IN_PROGRESS
            if (mode == DunningOperationalMode.SAFE) {
                allDue = allDue.stream()
                        .filter(a -> a.getStatus() == DunningAttempt.DunningStatus.IN_PROGRESS)
                        .toList();
                if (allDue.isEmpty()) {
                    log.info("SAFE mode: no crash-recovery IN_PROGRESS attempts — skipping batch");
                    dunningAlertService.evaluateAfterBatch(mode, dunningThrottleController.recentFailureRate());
                    dunningSloMonitor.checkSLOs();
                    return;
                }
                log.info("SAFE mode: processing {} crash-recovery IN_PROGRESS attempt(s) only", allDue.size());
            }

            // P5: cap batch to effective batch size for the current mode (throttle enforcement)
            int effectiveBatch = dunningThrottleController.effectiveBatchSize(mode);
            if (allDue.size() > effectiveBatch) {
                log.info("Throttle [mode={}]: capping batch from {} to {}",
                        mode.modeCode, allDue.size(), effectiveBatch);
                allDue = allDue.subList(0, effectiveBatch);
            }

            int totalDue = allDue.size();
            dunningMetrics.updateInFlightCount(totalDue);
            log.info("Processing {} due V1 dunning attempt(s) in chunks of {} [mode={}]",
                    totalDue, MAX_BATCH_SIZE, mode.modeCode);

            int size = allDue.size();
            for (int offset = 0; offset < size; offset += MAX_BATCH_SIZE) {
                List<DunningAttempt> chunk =
                        allDue.subList(offset, Math.min(offset + MAX_BATCH_SIZE, size));
                processChunk(chunk, txRequired, txRequiresNew);
            }

            // P5: post-batch observability — alert evaluation and SLO compliance check
            dunningAlertService.evaluateAfterBatch(mode, dunningThrottleController.recentFailureRate());
            dunningSloMonitor.checkSLOs();
        } finally {
            dunningMetrics.updateInFlightCount(0);
            processingLock.set(false);
        }
    }

    // ── Cancellation helper ───────────────────────────────────────────────────

    @Transactional
    public void cancelPendingAttempts(Long subscriptionId) {
        List<DunningAttempt> scheduled = dunningAttemptRepository
                .findBySubscriptionIdAndStatus(subscriptionId, DunningStatus.SCHEDULED);
        scheduled.forEach(a -> {
            a.setStatus(DunningStatus.FAILED);
            a.setLastError("Cancelled — subscription was manually cancelled");
        });
        dunningAttemptRepository.saveAll(scheduled);
        log.info("Cancelled {} pending dunning attempts for sub {}", scheduled.size(), subscriptionId);
    }

    // ── Chunk processing with batch-loaded maps ───────────────────────────────

    private void processChunk(List<DunningAttempt> chunk,
                               TransactionTemplate txRequired,
                               TransactionTemplate txRequiresNew) {
        List<Long> subIds = chunk.stream()
                .map(DunningAttempt::getSubscriptionId).distinct().toList();
        List<Long> invIds = chunk.stream()
                .map(DunningAttempt::getInvoiceId).distinct().toList();

        Map<Long, Subscription> subMap = subscriptionRepository.findAllById(subIds)
                .stream().collect(Collectors.toMap(Subscription::getId, s -> s));
        Map<Long, Invoice> invoiceMap = invoiceRepository.findAllById(invIds)
                .stream().collect(Collectors.toMap(Invoice::getId, i -> i));

        for (DunningAttempt attempt : chunk) {
            try {
                runSingleAttemptPhases(attempt.getId(), subMap, invoiceMap, txRequired, txRequiresNew);
            } catch (Exception e) {
                log.error("Unexpected uncaught exception for V1 dunning attempt {}: {}",
                        attempt.getId(), e.getMessage(), e);
            }
        }
    }

    // ── Phase split per attempt ───────────────────────────────────────────────

    private void runSingleAttemptPhases(Long attemptId,
                                         Map<Long, Subscription> subMap,
                                         Map<Long, Invoice> invoiceMap,
                                         TransactionTemplate txRequired,
                                         TransactionTemplate txRequiresNew) {
        MDC.put(MDC_ATTEMPT_ID, String.valueOf(attemptId));
        long attemptStart = dunningMetrics.startTiming();
        try {
            // Phase A — REQUIRED: validate, mark IN_PROGRESS, create/reuse PI
            MDC.put(MDC_PHASE, "A");
            V1PhaseAResult phaseA;
            long phaseAStart = dunningMetrics.startTiming();
            try {
                phaseA = txRequired.execute(status -> runPhaseA(attemptId, subMap, invoiceMap));
            } catch (Exception e) {
                log.error("V1 dunning attempt {} Phase A failed: {}", attemptId, e.getMessage(), e);
                dunningMetrics.recordPhaseLatency(phaseAStart, "a", "failed");
                return;
            }
            if (phaseA == null) {
                dunningMetrics.recordPhaseLatency(phaseAStart, "a", "skip");
                return;
            }
            dunningMetrics.recordPhaseLatency(phaseAStart, "a", "success");

            MDC.put(MDC_SUBSCRIPTION_ID, String.valueOf(phaseA.subId()));
            if (phaseA.invoice() != null) {
                MDC.put(MDC_INVOICE_ID, String.valueOf(phaseA.invoice().getId()));
            }
            MDC.put(MDC_IDEMPOTENCY_KEY, phaseA.idempotencyKey());

            // Pre-Phase B — REQUIRES_NEW: check/create execution log before gateway call
            MDC.put(MDC_PHASE, "pre-B");
            PreBResult preBResult;
            try {
                preBResult = checkOrCreateExecutionLog(phaseA, txRequiresNew);
            } catch (Exception e) {
                log.error("V1 dunning attempt {} pre-Phase B execution log failed: {}",
                        phaseA.attemptId(), e.getMessage(), e);
                return;
            }
            MDC.put(MDC_EXECUTION_ID, preBResult.executionId());

            // Phase B — no transaction: gateway call (skipped if outcome already in log)
            MDC.put(MDC_PHASE, "B");
            ChargeOutcome outcome;
            DunningRetryPolicy retryPolicy = null;
            long phaseBStart = dunningMetrics.startTiming();
            boolean gatewayActuallyCalled = false;
            if (preBResult.cachedOutcome().isPresent()) {
                outcome = preBResult.cachedOutcome().get();
                if (outcome == ChargeOutcome.FAILED) {
                    retryPolicy = DunningRetryPolicy.TERMINAL_DECLINED;
                }
                MDC.put(MDC_EXECUTION_LOG_STATE,
                        outcome == ChargeOutcome.SUCCESS ? "SUCCESS" : "FAILED");
                log.info("V1 attempt {} outcome resolved from execution log: {}",
                        phaseA.attemptId(), outcome);
            } else {
                gatewayActuallyCalled = true;
                try {
                    outcome = dunningGatewayCircuitBreaker.charge(
                            phaseA.piId(), phaseA.idempotencyKey());
                    if (outcome == ChargeOutcome.SUCCESS) {
                        gatewaySuccess.incrementAndGet();
                        dunningMetrics.incrementGatewaySuccess();
                        dunningThrottleController.recordGatewayOutcome(true);
                    } else {
                        retryPolicy = DunningRetryPolicy.TERMINAL_DECLINED;
                        gatewayFailed.incrementAndGet();
                        dunningMetrics.incrementGatewayFailure("declined");
                        dunningThrottleController.recordGatewayOutcome(false);
                    }
                } catch (CallNotPermittedException cbOpen) {
                    retryPolicy = DunningRetryPolicy.circuitOpen();
                    dunningMetrics.incrementCircuitBreakerRejected();
                    dunningMetrics.incrementRetry(retryPolicy.reasonCode);
                    dunningThrottleController.recordGatewayOutcome(false);

                    // P5: retry budget enforcement — budget OK → requeue; exhausted → dead-letter
                    if (dunningRetryBudget.tryConsumeRetryBudget()
                            && !dunningRetryBudget.isPerAttemptCapExceeded(phaseA.retryCount())) {
                        log.warn("V1 dunning attempt {} circuit breaker OPEN — leaving IN_PROGRESS with lease for requeue",
                                phaseA.attemptId());
                        return; // Phase C not called; attempt stays IN_PROGRESS until lease expires
                    }
                    // Budget exhausted or per-attempt cap exceeded: dead-letter this attempt
                    outcome = ChargeOutcome.FAILED;
                    retryPolicy = DunningRetryPolicy.TERMINAL_DECLINED;
                    dunningMetrics.recordRetryBudgetExhausted();
                    log.warn("V1 attempt {} retry budget exhausted on CB-open path (retryCount={}) — dead-lettering",
                            phaseA.attemptId(), phaseA.retryCount());
                } catch (Exception e) {
                    log.error("V1 gateway call threw for attempt {}: {}",
                            phaseA.attemptId(), e.getMessage(), e);
                    retryPolicy = DunningRetryPolicy.RETRIABLE_TRANSIENT;
                    outcome = ChargeOutcome.FAILED;
                    gatewayFailed.incrementAndGet();
                    dunningMetrics.incrementGatewayFailure("exception");
                    dunningMetrics.incrementRetry(retryPolicy.reasonCode);
                    dunningThrottleController.recordGatewayOutcome(false);
                }
            }
            if (gatewayActuallyCalled) {
                dunningMetrics.recordPhaseLatency(phaseBStart, "b",
                        outcome == ChargeOutcome.SUCCESS ? "success" : "failed");
            }

            // P5: for RETRIABLE_TRANSIENT, enforce retry budget before handing off to Phase C.
            // If budget is exhausted or per-attempt cap exceeded, reclassify as TERMINAL_DECLINED
            // so Phase C marks the attempt FAILED (dead-letter) rather than leaving it retryable.
            if (retryPolicy == DunningRetryPolicy.RETRIABLE_TRANSIENT) {
                if (!dunningRetryBudget.tryConsumeRetryBudget()
                        || dunningRetryBudget.isPerAttemptCapExceeded(phaseA.retryCount())) {
                    dunningMetrics.recordRetryBudgetExhausted();
                    log.warn("V1 attempt {} retry budget exhausted on transient path (retryCount={}) — dead-lettering",
                            phaseA.attemptId(), phaseA.retryCount());
                    retryPolicy = DunningRetryPolicy.TERMINAL_DECLINED;
                }
            }

            // Phase C — REQUIRES_NEW: update execution log + persist attempt/sub outcome
            MDC.put(MDC_PHASE, "C");
            final ChargeOutcome finalOutcome = outcome;
            final DunningRetryPolicy finalRetryPolicy = retryPolicy;
            long phaseCStart = dunningMetrics.startTiming();
            try {
                txRequiresNew.execute(status -> {
                    runPhaseC(phaseA, finalOutcome, finalRetryPolicy);
                    return null;
                });
                attemptsProcessed.incrementAndGet();
                dunningMetrics.incrementAttemptProcessed();
                if (finalOutcome == ChargeOutcome.FAILED) {
                    attemptsFailed.incrementAndGet();
                    dunningMetrics.incrementAttemptFailed("gateway_declined");
                }
                dunningMetrics.recordPhaseLatency(phaseCStart, "c", "success");
                dunningMetrics.recordAttemptLatency(attemptStart,
                        finalOutcome == ChargeOutcome.SUCCESS ? "success" : "failed");
            } catch (Exception e) {
                log.error("V1 dunning attempt {} Phase C failed: {}", phaseA.attemptId(), e.getMessage(), e);
                dunningMetrics.recordPhaseLatency(phaseCStart, "c", "failed");
            }
        } finally {
            MDC.remove(MDC_ATTEMPT_ID);
            MDC.remove(MDC_SUBSCRIPTION_ID);
            MDC.remove(MDC_INVOICE_ID);
            MDC.remove(MDC_PHASE);
            MDC.remove(MDC_IDEMPOTENCY_KEY);
            MDC.remove(MDC_EXECUTION_ID);
            MDC.remove(MDC_EXECUTION_LOG_STATE);
        }
    }

    // ── Phase A ───────────────────────────────────────────────────────────────

    private V1PhaseAResult runPhaseA(Long attemptId,
                                      Map<Long, Subscription> subMap,
                                      Map<Long, Invoice> invoiceMap) {
        DunningAttempt attempt = dunningAttemptRepository.findById(attemptId).orElse(null);
        if (attempt == null) {
            log.debug("V1 attempt {} not found on Phase A load — skipping", attemptId);
            return null;
        }

        // Generate a trace correlation ID for this processing cycle.
        // For crash-recovery paths the pre-B check may discover an existing executionId
        // in the INITIATED log and override this one for Phase B/C logging.
        String executionId = UUID.randomUUID().toString();

        DunningStatus currentStatus = attempt.getStatus();
        Long existingPiId = attempt.getPiId();

        // Crash-recovery: Phase A previously completed (IN_PROGRESS + piId persisted) but
        // Phase B/C did not.  Skip validation — hand the existing piId to Phase B with the
        // same idempotency key.  invoice is null; Phase C falls back to a fresh DB read.
        // Refresh the lease and increment retryCount so the budget engine can enforce the
        // per-attempt cap (MAX_RETRIES_PER_ATTEMPT).
        if (currentStatus == DunningStatus.IN_PROGRESS && existingPiId != null) {
            attempt.setRetryCount(attempt.getRetryCount() + 1); // P5: durable retry tracking
            attempt.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(LEASE_DURATION_MINUTES));
            dunningAttemptRepository.save(attempt);
            String key = idempotencyKey(attempt.getId(), existingPiId);
            log.debug("V1 attempt {} crash-recovery path: retryCount={} piId={} — refreshing lease",
                    attemptId, attempt.getRetryCount(), existingPiId);
            return new V1PhaseAResult(attempt.getId(), existingPiId,
                    attempt.getSubscriptionId(), key, attempt.getRetryCount(), null, executionId);
        }

        if (currentStatus != DunningStatus.SCHEDULED && currentStatus != DunningStatus.IN_PROGRESS) {
            log.debug("V1 attempt {} not in processable state (status={}) — skipping",
                    attemptId, currentStatus);
            return null;
        }

        if (currentStatus == DunningStatus.SCHEDULED) {
            attempt.setStatus(DunningStatus.IN_PROGRESS);
            attempt.setLeaseExpiresAt(LocalDateTime.now().plusMinutes(LEASE_DURATION_MINUTES));
            dunningAttemptRepository.save(attempt);
        }

        Subscription sub = subMap.get(attempt.getSubscriptionId());
        if (sub == null) {
            failAttemptInTx(attempt, "Subscription not found: " + attempt.getSubscriptionId());
            checkAndSuspendIfExhaustedInTx(attempt.getSubscriptionId());
            return null;
        }
        if (sub.getStatus() != SubscriptionStatus.PAST_DUE) {
            attempt.setStatus(DunningStatus.FAILED);
            attempt.setLastError("Subscription not in PAST_DUE (status=" + sub.getStatus() + ")");
            dunningAttemptRepository.save(attempt);
            log.debug("Skipping V1 dunning attempt {} — sub {} no longer PAST_DUE",
                    attempt.getId(), sub.getId());
            return null;
        }

        Invoice invoice = invoiceMap.get(attempt.getInvoiceId());
        if (invoice == null || invoice.getStatus() != InvoiceStatus.OPEN) {
            failAttemptInTx(attempt, "Invoice not OPEN: " + attempt.getInvoiceId());
            checkAndSuspendIfExhaustedInTx(sub);
            return null;
        }

        Long piId = attempt.getPiId();
        if (piId == null) {
            PaymentIntentDTO pi = paymentIntentService.createForInvoice(
                    invoice.getId(), invoice.getTotalAmount(), invoice.getCurrency());
            piId = pi.getId();
            attempt.setPiId(piId);
            dunningAttemptRepository.save(attempt);
        }

        return new V1PhaseAResult(attempt.getId(), piId, sub.getId(),
                idempotencyKey(attempt.getId(), piId), attempt.getRetryCount(), invoice, executionId);
    }

    // ── Pre-Phase B: execution log guard ─────────────────────────────────────

    /**
     * Checks (or creates) the execution log entry for this attempt and returns a
     * {@link PreBResult} carrying the cached gateway outcome (if known) and the
     * authoritative {@code executionId} to propagate through Phase B and Phase C.
     *
     * <ul>
     *   <li>SUCCESS in log → return {@code cachedOutcome=SUCCESS} — skip gateway entirely.</li>
     *   <li>FAILED in log  → return {@code cachedOutcome=FAILED} — skip gateway entirely.</li>
     *   <li>INITIATED in log → return {@code cachedOutcome=empty} — retry with same key;
     *       use existing log's {@code executionId} for trace continuity.</li>
     *   <li>No entry → create INITIATED with {@code phaseA.executionId()}, return empty.</li>
     * </ul>
     */
    private PreBResult checkOrCreateExecutionLog(V1PhaseAResult phaseA,
                                                  TransactionTemplate txRequiresNew) {
        return txRequiresNew.execute(status -> {
            Optional<DunningExecutionLog> existing =
                    executionLogRepository.findByIdempotencyKey(phaseA.idempotencyKey());
            if (existing.isPresent()) {
                DunningExecutionLog execLog = existing.get();
                String execId = execLog.getExecutionId() != null
                        ? execLog.getExecutionId() : phaseA.executionId();
                ExecutionState logState = execLog.getState();
                if (logState == ExecutionState.SUCCESS) {
                    return new PreBResult(Optional.of(ChargeOutcome.SUCCESS), execId);
                }
                if (logState == ExecutionState.FAILED) {
                    return new PreBResult(Optional.of(ChargeOutcome.FAILED), execId);
                }
                log.debug("V1 attempt {} execution log INITIATED — retrying Phase B with same idempotency key",
                        phaseA.attemptId());
                return new PreBResult(Optional.empty(), execId);
            }
            executionLogRepository.save(DunningExecutionLog.builder()
                    .attemptId(phaseA.attemptId())
                    .piId(phaseA.piId())
                    .idempotencyKey(phaseA.idempotencyKey())
                    .state(ExecutionState.INITIATED)
                    .executionId(phaseA.executionId())
                    .build());
            return new PreBResult(Optional.empty(), phaseA.executionId());
        });
    }

    // ── Phase C ───────────────────────────────────────────────────────────────

    private void runPhaseC(V1PhaseAResult phaseA, ChargeOutcome outcome,
                            DunningRetryPolicy retryPolicy) {
        DunningAttempt attempt = dunningAttemptRepository.findById(phaseA.attemptId()).orElseThrow();

        // Idempotency guard: if the attempt is already terminal (a prior Phase C run
        // committed successfully), skip re-applying invoice / subscription updates.
        if (attempt.getStatus() == DunningStatus.SUCCESS
                || attempt.getStatus() == DunningStatus.FAILED) {
            log.info("V1 attempt {} already {} — Phase C is a no-op",
                    phaseA.attemptId(), attempt.getStatus());
            return;
        }

        // Advance execution log to terminal state
        executionLogRepository.findByIdempotencyKey(phaseA.idempotencyKey()).ifPresentOrElse(
            logEntry -> {
                logEntry.setState(outcome == ChargeOutcome.SUCCESS
                        ? ExecutionState.SUCCESS : ExecutionState.FAILED);
                executionLogRepository.save(logEntry);
            },
            () -> executionLogRepository.save(DunningExecutionLog.builder()
                    .attemptId(phaseA.attemptId())
                    .piId(phaseA.piId())
                    .idempotencyKey(phaseA.idempotencyKey())
                    .executionId(phaseA.executionId())
                    .state(outcome == ChargeOutcome.SUCCESS
                            ? ExecutionState.SUCCESS : ExecutionState.FAILED)
                    .build())
        );

        if (outcome == ChargeOutcome.SUCCESS) {
            invoiceService.onPaymentSucceeded(attempt.getInvoiceId());

            Subscription fresh = subscriptionRepository.findById(phaseA.subId()).orElseThrow();
            // Carry invoice from Phase A; fall back to fresh DB read on crash-recovery path
            // (IN_PROGRESS+piId) where Phase A returned invoice=null.
            Invoice inv = phaseA.invoice() != null
                    ? phaseA.invoice()
                    : invoiceRepository.findById(attempt.getInvoiceId()).orElseThrow();
            fresh.setGraceUntil(null);
            if (inv.getPeriodEnd() != null) {
                fresh.setEndDate(inv.getPeriodEnd());
                fresh.setNextRenewalAt(inv.getPeriodEnd());
                fresh.setNextBillingDate(inv.getPeriodEnd());
            }
            subscriptionRepository.save(fresh);

            attempt.setStatus(DunningStatus.SUCCESS);
            dunningAttemptRepository.save(attempt);

            cancelRemainingAttempts(phaseA.subId(), attempt.getId());
            log.info("V1 dunning attempt {} succeeded for sub {} → ACTIVE",
                    attempt.getId(), phaseA.subId());
        } else {
            // P4: populate V62 failure classification fields from retry policy
            if (retryPolicy != null) {
                attempt.setFailureCategory(retryPolicy.reasonCode);
                attempt.setDecisionTaken(retryPolicy.retriable ? "schedule_retry" : "terminal");
                attempt.setDecisionReason(retryPolicy.retriable
                        ? "Retriable failure — next scheduled attempt will retry"
                        : "Terminal failure — no further attempts scheduled");
                attempt.setStoppedEarly(!retryPolicy.retriable);
            }
            failAttemptInTx(attempt, "Payment gateway declined");
            checkAndSuspendIfExhaustedInTx(phaseA.subId());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String idempotencyKey(Long attemptId, Long piId) {
        return "dunning:v1:" + attemptId + ":" + piId;
    }

    private void failAttemptInTx(DunningAttempt attempt, String error) {
        attempt.setStatus(DunningStatus.FAILED);
        attempt.setLastError(error);
        dunningAttemptRepository.save(attempt);
        log.warn("V1 dunning attempt {} failed: {}", attempt.getId(), error);
    }

    private void checkAndSuspendIfExhaustedInTx(Subscription sub) {
        long remaining = dunningAttemptRepository
                .countBySubscriptionIdAndStatus(sub.getId(), DunningStatus.SCHEDULED);
        if (remaining == 0) {
            sub.setStatus(SubscriptionStatus.SUSPENDED);
            sub.setGraceUntil(null);
            subscriptionRepository.save(sub);
            log.warn("Sub {} → SUSPENDED — all V1 dunning attempts exhausted", sub.getId());
        }
    }

    private void checkAndSuspendIfExhaustedInTx(Long subscriptionId) {
        subscriptionRepository.findById(subscriptionId).ifPresent(this::checkAndSuspendIfExhaustedInTx);
    }

    /**
     * Cancels sibling attempts (both V1 and V2) after a successful payment.
     *
     * <p>Only cancels SCHEDULED attempts and IN_PROGRESS attempts whose {@code piId} is null
     * (Phase A not yet complete — no gateway call in flight).  Never touches attempts with a
     * set {@code piId}: Phase A completed for those and a concurrent gateway call may be
     * in-flight.
     *
     * <p>The previous version filtered {@code dunningPolicyId == null}, which excluded all
     * V2 sibling attempts (V2 attempts always carry a non-null {@code dunningPolicyId}).
     * That filter has been removed: when a V1 attempt succeeds, any V2 siblings for the
     * same subscription must also be cancelled so the subscription is not charged again.
     */
    private void cancelRemainingAttempts(Long subscriptionId, Long succeededAttemptId) {
        List<DunningAttempt> candidates = dunningAttemptRepository
                .findBySubscriptionIdAndStatusIn(subscriptionId,
                        EnumSet.of(DunningStatus.SCHEDULED, DunningStatus.IN_PROGRESS));
        candidates.stream()
                .filter(a -> !a.getId().equals(succeededAttemptId))
                .filter(a -> a.getStatus() == DunningStatus.SCHEDULED ||
                             (a.getStatus() == DunningStatus.IN_PROGRESS && a.getPiId() == null))
                .forEach(a -> {
                    a.setStatus(DunningStatus.FAILED);
                    a.setLastError("Cancelled — earlier attempt succeeded");
                    dunningAttemptRepository.save(a);
                });
    }
}
