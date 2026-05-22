package com.firstclub.payments.recovery;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Dedicated per-outcome metrics for the UNKNOWN payment recovery pipeline.
 *
 * <p>Emits:
 * <ul>
 *   <li>{@code payment.unknown.recovery.resolved.total{outcome=SUCCEEDED|FAILED|MANUAL_REVIEW}}
 *       — one counter per reconciliation outcome type.</li>
 *   <li>{@code payment.unknown.recovery.attempt.error.total} — individual attempt
 *       reconciliation failures (gateway unreachable, DB error, etc.).</li>
 *   <li>{@code payment.unknown.recovery.batch.duration} — timer for the full batch run.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class UnknownOutcomeRecoveryMetrics {

    static final String METRIC_RESOLVED      = "payment.unknown.recovery.resolved.total";
    static final String METRIC_ATTEMPT_ERROR = "payment.unknown.recovery.attempt.error.total";
    static final String METRIC_BATCH_DURATION = "payment.unknown.recovery.batch.duration";
    static final String TAG_OUTCOME          = "outcome";

    private final MeterRegistry meterRegistry;

    private Counter resolvedSucceeded;
    private Counter resolvedFailed;
    private Counter resolvedManualReview;
    private Counter attemptErrors;

    @PostConstruct
    void init() {
        resolvedSucceeded = Counter.builder(METRIC_RESOLVED)
                .tag(TAG_OUTCOME, "SUCCEEDED")
                .description("UNKNOWN payment attempts resolved as SUCCEEDED via gateway query")
                .register(meterRegistry);
        resolvedFailed = Counter.builder(METRIC_RESOLVED)
                .tag(TAG_OUTCOME, "FAILED")
                .description("UNKNOWN payment attempts resolved as FAILED via gateway query")
                .register(meterRegistry);
        resolvedManualReview = Counter.builder(METRIC_RESOLVED)
                .tag(TAG_OUTCOME, "MANUAL_REVIEW")
                .description("UNKNOWN payment attempts escalated to manual review (still unresolvable)")
                .register(meterRegistry);
        attemptErrors = Counter.builder(METRIC_ATTEMPT_ERROR)
                .description("Individual attempt reconciliation errors (gateway failure, DB error)")
                .register(meterRegistry);
    }

    public void recordSucceeded()    { resolvedSucceeded.increment(); }
    public void recordFailed()       { resolvedFailed.increment(); }
    public void recordManualReview() { resolvedManualReview.increment(); }
    public void recordAttemptError() { attemptErrors.increment(); }

    public Timer.Sample startBatchTimer() {
        return Timer.start(meterRegistry);
    }

    public void stopBatchTimer(Timer.Sample sample) {
        sample.stop(Timer.builder(METRIC_BATCH_DURATION)
                .description("Duration of the UNKNOWN outcome recovery batch")
                .register(meterRegistry));
    }
}
