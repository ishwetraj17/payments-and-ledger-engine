package com.firstclub.payments.gateway.simulation;

import com.firstclub.payments.entity.PaymentAttempt;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.gateway.GatewayResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Production-grade simulated payment gateway with realistic behavioral distribution.
 *
 * <h3>Outcome distribution (REALISTIC mode, defaults)</h3>
 * <ul>
 *   <li>~85% SUCCEEDED — bimodal latency (75% fast ~200ms, 25% slow ~1500ms)</li>
 *   <li>~10% FAILED — realistic decline codes from {@link GatewayDeclineCode}</li>
 *   <li>~5% TIMEOUT — gateway did not respond within deadline (→ UNKNOWN reconciliation)</li>
 *   <li>~3% UNKNOWN — gateway acknowledged but hasn't settled (async reconciliation needed)</li>
 * </ul>
 *
 * <h3>Deterministic mode</h3>
 * Set {@code app.gateway.simulation.deterministic-seed != 0} for reproducible test fixtures.
 * Each unique (intentId, attemptNumber) pair produces the same outcome within a seed.
 *
 * <h3>Metrics emitted</h3>
 * {@code gateway.simulation.outcomes.total{outcome}} — outcome distribution.
 * {@code gateway.simulation.latency.seconds} — simulated call latency histogram.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RealisticGatewaySimulator {

    static final String METRIC_OUTCOMES = "gateway.simulation.outcomes.total";
    static final String METRIC_LATENCY  = "gateway.simulation.latency.seconds";

    private static final List<GatewayDeclineCode> DECLINE_POOL = List.of(
        GatewayDeclineCode.CARD_DECLINED,
        GatewayDeclineCode.INSUFFICIENT_FUNDS,
        GatewayDeclineCode.CARD_DECLINED,
        GatewayDeclineCode.DO_NOT_HONOR,
        GatewayDeclineCode.EXPIRED_CARD,
        GatewayDeclineCode.PROCESSING_ERROR,
        GatewayDeclineCode.ISSUER_UNAVAILABLE,
        GatewayDeclineCode.RESTRICTED_CARD,
        GatewayDeclineCode.STOLEN_CARD,
        GatewayDeclineCode.DUPLICATE_TRANSACTION
    );

    private final GatewaySimulationProperties props;
    private final MeterRegistry meterRegistry;

    private Counter succeededCounter;
    private Counter failedCounter;
    private Counter timeoutCounter;
    private Counter unknownCounter;
    private Counter requiresActionCounter;
    private Timer latencyTimer;

    @PostConstruct
    void init() {
        succeededCounter      = counter("SUCCEEDED");
        failedCounter         = counter("FAILED");
        timeoutCounter        = counter("TIMEOUT");
        unknownCounter        = counter("UNKNOWN");
        requiresActionCounter = counter("REQUIRES_ACTION");
        latencyTimer          = Timer.builder(METRIC_LATENCY)
                .description("Simulated gateway call latency distribution")
                .register(meterRegistry);
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Simulates a gateway call with realistic outcome and latency distribution.
     *
     * @param attempt the payment attempt being submitted
     * @param intent  the parent payment intent
     * @return a realistic {@link GatewayResult}
     */
    public GatewayResult simulate(PaymentAttempt attempt, PaymentIntentV2 intent) {
        long startNs = System.nanoTime();
        try {
            return doSimulate(attempt, intent);
        } finally {
            latencyTimer.record(System.nanoTime() - startNs, TimeUnit.NANOSECONDS);
        }
    }

    // ── Simulation logic ───────────────────────────────────────────────────────

    private GatewayResult doSimulate(PaymentAttempt attempt, PaymentIntentV2 intent) {
        Random rng = buildRng(intent.getId(), attempt.getAttemptNumber());
        String mode = props.getMode();
        return switch (mode) {
            case "ALWAYS_SUCCEED"         -> buildSuccess(rng, attempt);
            case "ALWAYS_FAIL"            -> buildFailure(rng, attempt, GatewayDeclineCode.CARD_DECLINED);
            case "ALWAYS_TIMEOUT"         -> buildTimeout(attempt);
            case "ALWAYS_UNKNOWN"         -> buildUnknown(attempt);
            case "ALWAYS_REQUIRES_ACTION" -> buildRequiresAction(rng, attempt);
            default                       -> realisticOutcome(rng, attempt, intent);
        };
    }

    private GatewayResult realisticOutcome(Random rng, PaymentAttempt attempt, PaymentIntentV2 intent) {
        // 3DS check runs first — short-circuits the normal outcome distribution
        if (props.getThreeDsRatePct() > 0 && rng.nextInt(100) < props.getThreeDsRatePct()) {
            return buildRequiresAction(rng, attempt);
        }

        int roll = rng.nextInt(100);
        int successThreshold = props.getSuccessRatePct();
        int failureThreshold = successThreshold + props.getFailureRatePct();
        int timeoutThreshold = failureThreshold + props.getTimeoutRatePct();

        if (roll < successThreshold) {
            return buildSuccess(rng, attempt);
        } else if (roll < failureThreshold) {
            GatewayDeclineCode code = DECLINE_POOL.get(rng.nextInt(DECLINE_POOL.size()));
            return buildFailure(rng, attempt, code);
        } else if (roll < timeoutThreshold) {
            return buildTimeout(attempt);
        } else {
            return buildUnknown(attempt);
        }
    }

    private GatewayResult buildSuccess(Random rng, PaymentAttempt attempt) {
        long latencyMs = simulateLatency(rng);
        simulateSleep(latencyMs);
        String txnId = buildTxnId(attempt);
        succeededCounter.increment();
        log.debug("[GATEWAY-SIM] SUCCEEDED txnId={} latencyMs={}", txnId, latencyMs);
        return GatewayResult.succeeded(txnId, "00", latencyMs);
    }

    private GatewayResult buildFailure(Random rng, PaymentAttempt attempt, GatewayDeclineCode code) {
        long latencyMs = simulateLatency(rng);
        simulateSleep(latencyMs);
        failedCounter.increment();
        log.debug("[GATEWAY-SIM] FAILED code={} latencyMs={}", code.getCode(), latencyMs);
        return GatewayResult.failed(code.getFailureCategory(), code.getCode(),
                code.getCode(), latencyMs);
    }

    private GatewayResult buildTimeout(PaymentAttempt attempt) {
        long timeoutMs = props.getMaxLatencyMs() + 200L;
        simulateSleep(timeoutMs);
        timeoutCounter.increment();
        log.debug("[GATEWAY-SIM] TIMEOUT");
        return GatewayResult.timeout(timeoutMs);
    }

    private GatewayResult buildUnknown(PaymentAttempt attempt) {
        long latencyMs = simulateLatency(ThreadLocalRandom.current());
        simulateSleep(latencyMs);
        String txnId = "ASYNC-" + buildTxnId(attempt);
        unknownCounter.increment();
        log.debug("[GATEWAY-SIM] UNKNOWN partialTxnId={}", txnId);
        return GatewayResult.unknown(txnId, null, latencyMs);
    }

    private GatewayResult buildRequiresAction(Random rng, PaymentAttempt attempt) {
        long latencyMs = simulateLatency(rng);
        simulateSleep(latencyMs);
        String txnId = "3DS-" + buildTxnId(attempt);
        requiresActionCounter.increment();
        log.debug("[GATEWAY-SIM] REQUIRES_ACTION (3DS) txnId={} latencyMs={}", txnId, latencyMs);
        return GatewayResult.requiresAction(txnId, latencyMs);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /** Bimodal latency: fast path around 200ms, slow path around 1500ms. */
    private long simulateLatency(Random rng) {
        int min = props.getMinLatencyMs();
        int max = props.getMaxLatencyMs();
        if (rng.nextInt(100) < props.getFastPathPct()) {
            int fastMax = Math.min(300, max);
            return min + rng.nextInt(Math.max(1, fastMax - min));
        }
        int slowMin = Math.max(min, 800);
        return slowMin + rng.nextInt(Math.max(1, max - slowMin));
    }

    private void simulateSleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private String buildTxnId(PaymentAttempt attempt) {
        String prefix = (attempt.getGatewayName() != null)
            ? attempt.getGatewayName().toUpperCase()
            : "SIM";
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
    }

    private Random buildRng(Long intentId, int attemptNumber) {
        if (props.getDeterministicSeed() != 0) {
            long seed = props.getDeterministicSeed() ^ (intentId * 31L) ^ attemptNumber;
            return new Random(seed);
        }
        return ThreadLocalRandom.current();
    }

    private Counter counter(String outcome) {
        return Counter.builder(METRIC_OUTCOMES)
                .description("Gateway simulation outcome distribution")
                .tag("outcome", outcome)
                .register(meterRegistry);
    }
}
