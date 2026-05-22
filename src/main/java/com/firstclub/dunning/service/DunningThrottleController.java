package com.firstclub.dunning.service;

import com.firstclub.dunning.entity.DunningAttempt;
import com.firstclub.dunning.repository.DunningAttemptRepository;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Computes the operational mode and effective batch size for the V1 dunning scheduler
 * based on real-time gateway health signals.
 *
 * <h3>Invariant protected</h3>
 * <p>The gateway's reject capacity must never be exceeded during degraded conditions.
 * Without dynamic throttling, a spike in gateway failures causes the next scheduler
 * cycle to submit the same full batch, amplifying load on an already-struggling gateway
 * and potentially cascading into a full service outage.
 *
 * <h3>Failure mode eliminated</h3>
 * <p>Retry storms: when failure rate climbs, a naïve scheduler continues at full throughput,
 * turning a transient partial outage into a sustained one.  This controller detects the
 * signal early (within 50 gateway calls) and reduces batch size proportionally, giving
 * the gateway headroom to recover while the scheduler continues draining the queue slowly.
 *
 * <h3>Sliding-window design</h3>
 * <p>A bounded deque of the last {@link #SAMPLE_WINDOW} gateway call outcomes
 * ({@code true}=success, {@code false}=failure) provides a low-latency failure rate
 * signal.  At 50 calls per window, mode transitions happen within 50 scheduler ticks,
 * well before a retry storm can compound.
 *
 * <h3>Touched code paths</h3>
 * <ul>
 *   <li>{@code DunningService.processDueAttempts()} — reads {@link #currentMode()} and
 *       {@link #effectiveBatchSize(DunningOperationalMode)} before attempt selection.</li>
 *   <li>{@code DunningService.runSingleAttemptPhases()} — calls
 *       {@link #recordGatewayOutcome(boolean)} after Phase B completes.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DunningThrottleController {

    // Mode thresholds — gateway failure rate over the sliding window
    static final double FAILURE_RATE_SAFE_THRESHOLD      = 0.70; // ≥70% → SAFE
    static final double FAILURE_RATE_THROTTLED_THRESHOLD = 0.40; // ≥40% → THROTTLED

    // Maximum number of outcomes tracked in the sliding window
    static final int SAMPLE_WINDOW = 50;

    // Queue depth above which the scheduler shifts to THROTTLED even when failure rate is low
    static final long QUEUE_DEPTH_THROTTLE_THRESHOLD = 500L;

    private final DunningGatewayCircuitBreaker circuitBreaker;
    private final DunningAttemptRepository     dunningAttemptRepository;

    // Thread-safe sliding window of recent gateway call outcomes
    private final ConcurrentLinkedDeque<Boolean> recentResults = new ConcurrentLinkedDeque<>();

    /**
     * Records the outcome of a live gateway call into the sliding window.
     *
     * <p>Must be called after every Phase B gateway invocation ({@code charge()} returned
     * or threw), including circuit-breaker-rejected calls (which count as failures).
     *
     * @param success {@code true} if the gateway returned {@link com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome#SUCCESS};
     *                {@code false} for all failure outcomes including CB rejection
     */
    public void recordGatewayOutcome(boolean success) {
        recentResults.addLast(success);
        // Maintain bounded window: trim oldest entries beyond SAMPLE_WINDOW
        while (recentResults.size() > SAMPLE_WINDOW) {
            recentResults.pollFirst();
        }
    }

    /**
     * Computes the operational mode for the current scheduler cycle.
     *
     * <p>Evaluation order (highest-priority first):
     * <ol>
     *   <li>Failure rate ≥ {@link #FAILURE_RATE_SAFE_THRESHOLD} → {@link DunningOperationalMode#SAFE}</li>
     *   <li>Failure rate ≥ {@link #FAILURE_RATE_THROTTLED_THRESHOLD} OR CB not CLOSED OR
     *       queue depth &gt; {@link #QUEUE_DEPTH_THROTTLE_THRESHOLD} → {@link DunningOperationalMode#THROTTLED}</li>
     *   <li>All signals nominal → {@link DunningOperationalMode#NORMAL}</li>
     * </ol>
     */
    public DunningOperationalMode currentMode() {
        double failureRate = recentFailureRate();
        CircuitBreaker.State cbState   = circuitBreaker.getState(DunningGatewayCircuitBreaker.DEFAULT_GATEWAY);
        long queueDepth = dunningAttemptRepository.countByStatus(DunningAttempt.DunningStatus.SCHEDULED);

        if (failureRate >= FAILURE_RATE_SAFE_THRESHOLD) {
            log.warn("[dunning-throttle] SAFE mode — recent failure rate {:.1f}% ≥ {:.0f}%",
                    failureRate * 100, FAILURE_RATE_SAFE_THRESHOLD * 100);
            return DunningOperationalMode.SAFE;
        }

        if (failureRate >= FAILURE_RATE_THROTTLED_THRESHOLD
                || cbState != CircuitBreaker.State.CLOSED
                || queueDepth > QUEUE_DEPTH_THROTTLE_THRESHOLD) {
            log.info("[dunning-throttle] THROTTLED mode — failureRate={:.1f}% cbState={} queueDepth={}",
                    failureRate * 100, cbState, queueDepth);
            return DunningOperationalMode.THROTTLED;
        }

        return DunningOperationalMode.NORMAL;
    }

    /**
     * Returns the effective batch size for the given mode.
     * Delegates to {@link DunningOperationalMode#maxBatchSize} — kept as a separate
     * method so call sites have a stable API if the size computation ever needs
     * additional factors (e.g. per-node scaling).
     */
    public int effectiveBatchSize(DunningOperationalMode mode) {
        return mode.maxBatchSize;
    }

    /**
     * Returns the current gateway failure rate computed from the sliding window.
     *
     * <p>Returns {@code 0.0} when no outcomes have been recorded yet (start of service
     * or after a long idle period) — the system defaults to NORMAL mode until it has
     * observed enough traffic to make a meaningful decision.
     */
    public double recentFailureRate() {
        List<Boolean> snapshot = List.copyOf(recentResults);
        if (snapshot.isEmpty()) return 0.0;
        long failures = snapshot.stream().filter(r -> !r).count();
        return (double) failures / snapshot.size();
    }
}
