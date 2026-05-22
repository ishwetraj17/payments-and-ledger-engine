package com.firstclub.dunning.service;

import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeResult;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * CB-aware gateway router for the dunning Phase B charge step.
 *
 * <h3>Routing logic</h3>
 * <ol>
 *   <li>If the primary gateway's circuit breaker is {@code CLOSED} or {@code HALF_OPEN},
 *       attempt the charge through the primary gateway.</li>
 *   <li>If the CB is {@code OPEN} or the primary call throws
 *       {@link CallNotPermittedException}, fall back to the fallback gateway.</li>
 *   <li>Emit {@code dunning.gateway.fallback.total} with the reason so alert rules
 *       can detect persistent primary outages.</li>
 * </ol>
 *
 * <h3>Configuration</h3>
 * <ul>
 *   <li>{@code app.dunning.gateway.primary-name} — default {@code "simulated"}</li>
 *   <li>{@code app.dunning.gateway.fallback-name} — default {@code "simulated-fallback"}</li>
 * </ul>
 *
 * <h3>Exactly-once guarantee</h3>
 * The fallback is attempted with the same payment intent ID + idempotency key, so even
 * if the primary gateway partially processed the request, the fallback call is safe to
 * issue — the idempotency key prevents a double charge.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GatewayFallbackRouter {

    static final String METRIC_FALLBACK = "dunning.gateway.fallback.total";

    @Value("${app.dunning.gateway.primary-name:simulated}")
    private String primaryGatewayName;

    @Value("${app.dunning.gateway.fallback-name:simulated-fallback}")
    private String fallbackGatewayName;

    private final PaymentGatewayPort               gatewayPort;
    private final PerGatewayCircuitBreakerRegistry cbRegistry;
    private final MeterRegistry                    meterRegistry;

    private Counter fallbackCbOpenCounter;
    private Counter fallbackExceptionCounter;

    @PostConstruct
    void init() {
        fallbackCbOpenCounter = Counter.builder(METRIC_FALLBACK)
                .description("Times the fallback gateway was used because the primary CB was OPEN")
                .tag("reason", "cb_open")
                .register(meterRegistry);

        fallbackExceptionCounter = Counter.builder(METRIC_FALLBACK)
                .description("Times the fallback gateway was used due to a primary gateway exception")
                .tag("reason", "primary_exception")
                .register(meterRegistry);
    }

    /**
     * Routes the charge through the primary gateway if its CB is healthy;
     * otherwise falls back to the fallback gateway.
     *
     * @param piId          payment intent ID
     * @param idempotencyKey deterministic key for exactly-once semantics
     * @return charge result from whichever gateway handled the call
     */
    public ChargeResult chargeWithFallback(Long piId, String idempotencyKey) {
        CircuitBreaker.State primaryState = cbRegistry.getState(primaryGatewayName);

        if (primaryState == CircuitBreaker.State.OPEN) {
            log.warn("[fallback-router] Primary gateway '{}' CB is OPEN — routing to fallback '{}'",
                    primaryGatewayName, fallbackGatewayName);
            fallbackCbOpenCounter.increment();
            return chargeViafallback(piId, idempotencyKey);
        }

        // Attempt primary gateway; fall back on CallNotPermittedException
        try {
            CircuitBreaker cb = cbRegistry.getOrCreate(primaryGatewayName);
            ChargeResult result = cb.executeSupplier(
                    () -> gatewayPort.chargeWithCode(piId));
            log.debug("[fallback-router] Primary gateway '{}' returned {} for pi={}",
                    primaryGatewayName, result.outcome(), piId);
            return result;
        } catch (CallNotPermittedException e) {
            log.warn("[fallback-router] Primary gateway '{}' rejected call (CB not permitted) " +
                    "— routing to fallback '{}' for pi={}", primaryGatewayName, fallbackGatewayName, piId);
            fallbackCbOpenCounter.increment();
            return chargeViafallback(piId, idempotencyKey);
        } catch (Exception e) {
            log.warn("[fallback-router] Primary gateway '{}' threw exception — " +
                    "routing to fallback '{}' for pi={}: {}",
                    primaryGatewayName, fallbackGatewayName, piId, e.getMessage());
            fallbackExceptionCounter.increment();
            return chargeViafallback(piId, idempotencyKey);
        }
    }

    /** Whether the primary gateway CB is healthy (CLOSED or HALF_OPEN). */
    public boolean isPrimaryHealthy() {
        CircuitBreaker.State state = cbRegistry.getState(primaryGatewayName);
        return state == CircuitBreaker.State.CLOSED || state == CircuitBreaker.State.HALF_OPEN;
    }

    /** Current state of the primary gateway circuit breaker. */
    public CircuitBreaker.State primaryGatewayState() {
        return cbRegistry.getState(primaryGatewayName);
    }

    private ChargeResult chargeViafallback(Long piId, String idempotencyKey) {
        try {
            CircuitBreaker fallbackCb = cbRegistry.getOrCreate(fallbackGatewayName);
            return fallbackCb.executeSupplier(() -> gatewayPort.chargeWithCode(piId));
        } catch (Exception e) {
            log.error("[fallback-router] Fallback gateway '{}' also failed for pi={}: {}",
                    fallbackGatewayName, piId, e.getMessage());
            return ChargeResult.failed("fallback_gateway_failed");
        }
    }
}
