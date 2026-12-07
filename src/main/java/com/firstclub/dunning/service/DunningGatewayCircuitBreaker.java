package com.firstclub.dunning.service;

import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Resilience4j circuit breaker guard for dunning gateway calls.
 *
 * <h3>Per-gateway isolation</h3>
 * <p>Delegates to {@link PerGatewayCircuitBreakerRegistry} so each gateway adapter
 * has its own independent failure window.  A failure burst on gateway A cannot trip
 * the circuit breaker for gateway B.
 *
 * <h3>Backward compatibility</h3>
 * <p>The two-argument {@link #charge(Long, String)} overload uses {@code "default"} as
 * the gateway name — it resolves to the same single-gateway CB as the pre-Phase-1.2
 * implementation, so existing callers that don't yet pass a gateway name continue to work.
 *
 * <h3>Configuration</h3>
 * <ul>
 *   <li>Failure rate ≥ 50% over a 10-call sliding window → OPEN</li>
 *   <li>Open state waits 30 seconds before transitioning to HALF_OPEN</li>
 *   <li>3 probe calls in HALF_OPEN; if all succeed → CLOSED</li>
 * </ul>
 *
 * <h3>Test seam</h3>
 * <p>The package-private constructor accepts a pre-built {@link CircuitBreaker}
 * directly so unit tests can inject a specific state (OPEN, HALF_OPEN, etc.)
 * without a real {@link PerGatewayCircuitBreakerRegistry}.
 */
@Component
@Slf4j
public class DunningGatewayCircuitBreaker {

    static final String DEFAULT_GATEWAY = "default";

    private final PaymentGatewayPort               paymentGatewayPort;
    private final PerGatewayCircuitBreakerRegistry perGatewayRegistry;
    // Null in the production path; non-null only in the package-private test-seam constructor.
    private final CircuitBreaker                   legacyCircuitBreaker;

    /** Production constructor — uses per-gateway registry. */
    @Autowired
    public DunningGatewayCircuitBreaker(PaymentGatewayPort paymentGatewayPort,
                                         PerGatewayCircuitBreakerRegistry perGatewayRegistry) {
        this.paymentGatewayPort   = paymentGatewayPort;
        this.perGatewayRegistry    = perGatewayRegistry;
        this.legacyCircuitBreaker  = null;
    }

    /**
     * Test-seam constructor — injects a pre-built CB and the metrics bean for event wiring.
     * Keeps existing test code (DunningP4ResilienceTest, DunningServiceTest, etc.) compiling
     * without changes.
     */
    DunningGatewayCircuitBreaker(PaymentGatewayPort paymentGatewayPort,
                                  DunningMetrics dunningMetrics,
                                  CircuitBreaker circuitBreaker) {
        this.paymentGatewayPort  = paymentGatewayPort;
        this.perGatewayRegistry   = null;
        this.legacyCircuitBreaker = circuitBreaker;
        // dunningMetrics captured in closure — not stored as a field
        circuitBreaker.getEventPublisher().onStateTransition(event -> {
            String toState = event.getStateTransition().getToState().name();
            dunningMetrics.recordCircuitBreakerState(toState);
            log.warn("[dunning-cb] state transition: {} → {}",
                    event.getStateTransition().getFromState().name(), toState);
        });
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Charges via the named gateway's circuit breaker.
     *
     * <p>Each distinct {@code gatewayName} has an independent failure window — a failure
     * on {@code "stripe"} will not open the circuit breaker for {@code "braintree"}.
     *
     * @throws io.github.resilience4j.circuitbreaker.CallNotPermittedException when OPEN
     */
    public ChargeOutcome charge(Long piId, String idempotencyKey, String gatewayName) {
        CircuitBreaker cb = resolveCircuitBreaker(gatewayName);
        return cb.executeSupplier(
                () -> paymentGatewayPort.charge(piId, idempotencyKey));
    }

    /**
     * Backward-compatible overload — uses {@value DEFAULT_GATEWAY} circuit breaker.
     *
     * @throws io.github.resilience4j.circuitbreaker.CallNotPermittedException when OPEN
     */
    public ChargeOutcome charge(Long piId, String idempotencyKey) {
        return charge(piId, idempotencyKey, DEFAULT_GATEWAY);
    }

    /**
     * Returns the current state of the named gateway's circuit breaker.
     * Returns {@link CircuitBreaker.State#CLOSED} if no CB has been created for this gateway yet.
     */
    public CircuitBreaker.State getState(String gatewayName) {
        if (legacyCircuitBreaker != null) {
            return legacyCircuitBreaker.getState();
        }
        return perGatewayRegistry.getState(gatewayName);
    }

    /** @deprecated Use {@link #getState(String)} with an explicit gateway name. */
    @Deprecated
    public CircuitBreaker.State getState() {
        return getState(DEFAULT_GATEWAY);
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private CircuitBreaker resolveCircuitBreaker(String gatewayName) {
        if (legacyCircuitBreaker != null) {
            return legacyCircuitBreaker;
        }
        return perGatewayRegistry.getOrCreate(gatewayName);
    }
}
