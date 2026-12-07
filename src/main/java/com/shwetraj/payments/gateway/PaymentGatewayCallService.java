package com.shwetraj.payments.gateway;

import com.shwetraj.payments.entity.FailureCategory;
import com.shwetraj.payments.entity.PaymentAttempt;
import com.shwetraj.payments.entity.PaymentIntentV2;
import com.shwetraj.platform.chaos.FailureInjectionService;
import com.shwetraj.platform.chaos.FailureScenario;
import com.shwetraj.platform.observability.PaymentObservations;
import io.micrometer.observation.Observation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Encapsulates the mechanics of submitting a payment request to a gateway.
 *
 * <h3>Responsibilities</h3>
 * <ol>
 *   <li>Generate a deterministic {@code gateway_idempotency_key} in the format
 *       {@code payments-ledger:{intentId}:{attemptNumber}}.</li>
 *   <li>Stamp the attempt with {@code gatewayIdempotencyKey}, {@code startedAt},
 *       and {@code processorNodeId} before dispatch.</li>
 *   <li>Simulate or delegate the actual gateway call and return a
 *       {@link GatewayResult}.</li>
 *   <li>Return {@link GatewayResult#timeout} for timed-out calls — NOT a failure.</li>
 * </ol>
 *
 * <h3>UNKNOWN vs FAILURE</h3>
 * A timeout from the gateway is <strong>not</strong> equivalent to a declined transaction.
 * The gateway may have processed the payment after the client deadline elapsed.  Returning
 * {@link GatewayResultStatus#TIMEOUT} signals that the outcome is undetermined; the
 * async recovery scheduler will poll the gateway for the true status.
 *
 * <h3>Testability</h3>
 * The inner simulation can be replaced by overriding {@link #simulateGatewayCall}.
 */
@Service
@Slf4j
public class PaymentGatewayCallService {

    /** Timeout threshold in milliseconds (configurable; default 5 000 ms). */
    @Value("${payments.gateway.timeout-ms:5000}")
    private long gatewayTimeoutMs;

    /**
     * Fraction of simulated calls that will produce a {@code TIMEOUT/UNKNOWN} outcome
     * (configurable; default 0 \u2014 no simulated timeouts in production simulation).
     */
    @Value("${payments.gateway.simulated-timeout-rate:0}")
    private int simulatedTimeoutRate;   // 0-100 (percent)

    /** Optional failure injection service \u2014 null in prod (bean is @Profile("!prod")). */
    @Nullable
    @Autowired(required = false)
    private FailureInjectionService failureInjectionService;

    /** Optional observation factory \u2014 null in unit-test contexts. */
    @Nullable
    @Autowired(required = false)
    private PaymentObservations paymentObservations;

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Submits a payment attempt to the gateway.
     *
     * <p>Side effects on {@code attempt} (caller must save after this returns):
     * <ul>
     *   <li>{@code gatewayIdempotencyKey} set to {@code payments-ledger:{intentId}:{attemptNumber}}</li>
     *   <li>{@code startedAt} set to current JVM time</li>
     *   <li>{@code processorNodeId} set to this node's hostname identifier</li>
     * </ul>
     *
     * @param attempt the INITIATED/STARTED attempt to dispatch
     * @param intent  the parent payment intent (for amount, currency, idempotency context)
     * @return normalised {@link GatewayResult}; never null
     */
    public GatewayResult submitPayment(PaymentAttempt attempt, PaymentIntentV2 intent) {
        String idempotencyKey = buildGatewayIdempotencyKey(
                intent.getId(), attempt.getAttemptNumber());

        attempt.setGatewayIdempotencyKey(idempotencyKey);
        attempt.setStartedAt(LocalDateTime.now());
        attempt.setProcessorNodeId(resolveProcessorNodeId());

        log.info("[GATEWAY] Submitting payment: intentId={} attemptId={} attemptNumber={} "
                        + "gateway={} idempotencyKey={}",
                intent.getId(), attempt.getId(), attempt.getAttemptNumber(),
                attempt.getGatewayName(), idempotencyKey);

        String gatewayName = attempt.getGatewayName() != null ? attempt.getGatewayName() : "default";
        Observation obs = paymentObservations != null
                ? paymentObservations.gatewayCall(gatewayName, intent.getId()).start()
                : Observation.NOOP.start();

        long startNanos = System.nanoTime();
        GatewayResult result;
        try {
            result = simulateGatewayCall(attempt, intent);
            if (!result.isSucceeded()) {
                obs.event(Observation.Event.of("gateway.decline", result.status().name()));
            }
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
        long elapsed = (System.nanoTime() - startNanos) / 1_000_000;

        log.info("[GATEWAY] Result: intentId={} attemptId={} status={} latencyMs={}",
                intent.getId(), attempt.getId(), result.status(), elapsed);

        return result;
    }

    /**
     * Builds the deterministic gateway idempotency key.
     *
     * <p>Format: {@code payments-ledger:{intentId}:{attemptNumber}}.
     * This is safe to re-submit: the gateway will recognise the key and return
     * the same response without processing the payment again.
     *
     * @param intentId      payment intent ID
     * @param attemptNumber 1-based attempt sequence number
     * @return idempotency key string
     */
    public String buildGatewayIdempotencyKey(Long intentId, int attemptNumber) {
        return "payments-ledger:" + intentId + ":" + attemptNumber;
    }

    // ── Simulation \u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500

    /**
     * Simulated gateway call.  Override in tests to inject controlled outcomes.
     *
     * <p>Default behaviour:
     * <ul>
     *   <li>If {@code simulatedTimeoutRate > 0} and the random seed hits it \u2192 TIMEOUT.</li>
     *   <li>First attempt \u2192 SUCCEEDED.</li>
     *   <li>Otherwise \u2192 SUCCEEDED.</li>
     * </ul>
     */
    protected GatewayResult simulateGatewayCall(PaymentAttempt attempt, PaymentIntentV2 intent) {
        // Chaos / failure injection — checked before simulated-timeout-rate (injection takes precedence)
        if (failureInjectionService != null) {
            // Artificial latency injection
            int latencyMs = failureInjectionService.getGatewayLatencyMs();
            if (latencyMs > 0) {
                try {
                    log.debug("[GATEWAY-SIM] Injecting {}ms latency for attempt {}", latencyMs, attempt.getId());
                    Thread.sleep(latencyMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failureInjectionService.shouldInject(FailureScenario.GATEWAY_TIMEOUT)) {
                log.warn("[GATEWAY-SIM] CHAOS: injecting TIMEOUT for attempt {}", attempt.getId());
                return GatewayResult.timeout(gatewayTimeoutMs);
            }
            if (failureInjectionService.shouldInject(FailureScenario.GATEWAY_FAILURE)) {
                log.warn("[GATEWAY-SIM] CHAOS: injecting FAILURE for attempt {}", attempt.getId());
                return GatewayResult.failed(FailureCategory.ISSUER_DECLINE,
                        "Chaos-injected hard decline", "chaos_injected_decline", 0L);
            }
        }

        // Legacy simulated-timeout-rate property (kept for backward compatibility)
        if (simulatedTimeoutRate > 0) {
            int roll = (int) (Math.random() * 100);
            if (roll < simulatedTimeoutRate) {
                log.debug("[GATEWAY-SIM] Injecting simulated TIMEOUT for attempt {}", attempt.getId());
                return GatewayResult.timeout(gatewayTimeoutMs);
            }
        }

        String txnId = attempt.getGatewayName().toUpperCase()
                + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
        return GatewayResult.succeeded(txnId, "SUCCESS", 0L);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String resolveProcessorNodeId() {
        try {
            return InetAddress.getLocalHost().getHostName()
                    + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        } catch (Exception e) {
            return "unknown-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        }
    }
}
