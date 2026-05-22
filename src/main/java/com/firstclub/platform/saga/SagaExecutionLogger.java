package com.firstclub.platform.saga;

import com.firstclub.platform.saga.entity.SagaExecution;
import com.firstclub.platform.saga.entity.SagaStep;
import com.firstclub.platform.saga.repository.SagaExecutionRepository;
import com.firstclub.platform.saga.repository.SagaStepRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Lightweight, non-invasive service for recording saga execution and step lifecycle
 * events to the {@code saga_executions} / {@code saga_steps} tables (V96).
 *
 * <h3>Isolation guarantee</h3>
 * Every public method runs in a separate transaction ({@link Propagation#REQUIRES_NEW})
 * so that logging a failure never causes a rollback of the surrounding business
 * transaction, and a business rollback never silently discards the log record.
 *
 * <h3>Usage pattern</h3>
 * <pre>{@code
 * Long sagaId = logger.startSaga("PAYMENT_INTENT_CREATION", intent.getId().toString(),
 *                                correlationId, merchantId);
 * try {
 *     logger.startStep(sagaId, "RESERVE_PAYMENT");
 *     reservePayment(intent);
 *     logger.completeStep(sagaId, "RESERVE_PAYMENT");
 *
 *     logger.startStep(sagaId, "PUBLISH_EVENT");
 *     publishEvent(intent);
 *     logger.completeStep(sagaId, "PUBLISH_EVENT");
 *
 *     logger.completeSaga(sagaId);
 * } catch (Exception e) {
 *     logger.failSaga(sagaId, e.getMessage());
 *     throw e;
 * }
 * }</pre>
 *
 * <h3>Metrics</h3>
 * <ul>
 *   <li>{@code saga.started.total} — total sagas started</li>
 *   <li>{@code saga.completed.total} — total sagas completed</li>
 *   <li>{@code saga.failed.total} — total sagas failed</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SagaExecutionLogger {

    private final SagaExecutionRepository executionRepo;
    private final SagaStepRepository      stepRepo;
    private final MeterRegistry           meterRegistry;

    private Counter sagaStarted;
    private Counter sagaCompleted;
    private Counter sagaFailed;

    @PostConstruct
    void registerMetrics() {
        sagaStarted   = Counter.builder("saga.started.total")
                .description("Total saga executions started")
                .register(meterRegistry);
        sagaCompleted = Counter.builder("saga.completed.total")
                .description("Total saga executions completed successfully")
                .register(meterRegistry);
        sagaFailed    = Counter.builder("saga.failed.total")
                .description("Total saga executions that failed")
                .register(meterRegistry);
    }

    /**
     * Records or restarts a saga execution.  If an execution already exists for
     * (sagaType, sagaRef), it is reset to STARTED; otherwise a new record is created.
     *
     * @param sagaType      saga type constant (e.g. "PAYMENT_INTENT_CREATION")
     * @param sagaRef       business-entity reference key
     * @param correlationId request/trace correlation ID
     * @param merchantId    owning merchant
     * @return the saga execution ID, to be passed to subsequent step/complete/fail calls
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Long startSaga(String sagaType, String sagaRef, String correlationId, Long merchantId) {
        SagaExecution execution = executionRepo.findBySagaTypeAndSagaRef(sagaType, sagaRef)
                .orElseGet(() -> SagaExecution.builder()
                        .sagaType(sagaType)
                        .sagaRef(sagaRef)
                        .correlationId(correlationId)
                        .merchantId(merchantId)
                        .build());

        execution.setStatus("STARTED");
        execution.setStartedAt(LocalDateTime.now());
        execution.setCompletedAt(null);
        execution.setErrorMessage(null);
        if (execution.getCorrelationId() == null) {
            execution.setCorrelationId(correlationId);
        }

        SagaExecution saved = executionRepo.save(execution);
        sagaStarted.increment();
        log.debug("[SAGA] Started sagaType={} sagaRef={} id={}", sagaType, sagaRef, saved.getId());
        return saved.getId();
    }

    /**
     * Records the start of a named step within an existing saga execution.
     * If a step record already exists (retry), its attempt count is incremented.
     *
     * @param sagaId   the saga execution ID returned by {@link #startSaga}
     * @param stepName the step name constant (e.g. "RESERVE_PAYMENT")
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void startStep(Long sagaId, String stepName) {
        SagaExecution saga = executionRef(sagaId);
        Optional<SagaStep> existing = stepRepo.findBySagaIdAndStepName(sagaId, stepName);

        SagaStep step;
        if (existing.isPresent()) {
            step = existing.get();
            step.setStatus("STARTED");
            step.setStartedAt(LocalDateTime.now());
            step.setCompletedAt(null);
            step.setErrorMessage(null);
            step.setAttemptCount(step.getAttemptCount() + 1);
        } else {
            step = SagaStep.builder()
                    .saga(saga)
                    .stepName(stepName)
                    .status("STARTED")
                    .build();
        }
        stepRepo.save(step);
        log.debug("[SAGA] Step started sagaId={} step={}", sagaId, stepName);
    }

    /**
     * Marks a step as successfully completed.
     *
     * @param sagaId   the saga execution ID
     * @param stepName the step name
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void completeStep(Long sagaId, String stepName) {
        stepRepo.findBySagaIdAndStepName(sagaId, stepName).ifPresentOrElse(
                step -> {
                    step.setStatus("COMPLETED");
                    step.setCompletedAt(LocalDateTime.now());
                    stepRepo.save(step);
                    log.debug("[SAGA] Step completed sagaId={} step={}", sagaId, stepName);
                },
                () -> log.warn("[SAGA] completeStep called for unknown step sagaId={} step={}",
                        sagaId, stepName)
        );
    }

    /**
     * Marks a step as failed and records the error message.
     *
     * @param sagaId       the saga execution ID
     * @param stepName     the step name
     * @param errorMessage the failure reason
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failStep(Long sagaId, String stepName, String errorMessage) {
        stepRepo.findBySagaIdAndStepName(sagaId, stepName).ifPresentOrElse(
                step -> {
                    step.setStatus("FAILED");
                    step.setCompletedAt(LocalDateTime.now());
                    step.setErrorMessage(truncate(errorMessage, 2000));
                    stepRepo.save(step);
                    log.warn("[SAGA] Step failed sagaId={} step={} error={}", sagaId, stepName, errorMessage);
                },
                () -> log.warn("[SAGA] failStep called for unknown step sagaId={} step={}",
                        sagaId, stepName)
        );
    }

    /**
     * Marks the saga execution as successfully completed.
     *
     * @param sagaId the saga execution ID
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void completeSaga(Long sagaId) {
        executionRepo.findById(sagaId).ifPresentOrElse(
                execution -> {
                    execution.setStatus("COMPLETED");
                    execution.setCompletedAt(LocalDateTime.now());
                    executionRepo.save(execution);
                    sagaCompleted.increment();
                    log.debug("[SAGA] Completed sagaId={}", sagaId);
                },
                () -> log.warn("[SAGA] completeSaga called for unknown sagaId={}", sagaId)
        );
    }

    /**
     * Marks the saga execution as failed and records the error message.
     *
     * @param sagaId       the saga execution ID
     * @param errorMessage the failure reason
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failSaga(Long sagaId, String errorMessage) {
        executionRepo.findById(sagaId).ifPresentOrElse(
                execution -> {
                    execution.setStatus("FAILED");
                    execution.setCompletedAt(LocalDateTime.now());
                    execution.setErrorMessage(truncate(errorMessage, 2000));
                    executionRepo.save(execution);
                    sagaFailed.increment();
                    log.warn("[SAGA] Failed sagaId={} error={}", sagaId, errorMessage);
                },
                () -> log.warn("[SAGA] failSaga called for unknown sagaId={}", sagaId)
        );
    }

    /**
     * Looks up the saga execution record for a given type and business reference.
     *
     * @param sagaType the saga type constant
     * @param sagaRef  the business-entity reference key
     * @return the matching execution, or empty if not found
     */
    @Transactional(readOnly = true)
    public Optional<SagaExecution> findSaga(String sagaType, String sagaRef) {
        return executionRepo.findBySagaTypeAndSagaRef(sagaType, sagaRef);
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private SagaExecution executionRef(Long sagaId) {
        return executionRepo.getReferenceById(sagaId);
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
