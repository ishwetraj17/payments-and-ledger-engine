package com.firstclub.dunning.service;

import com.firstclub.dunning.config.CircuitBreakerProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Creates and caches one Resilience4j {@link CircuitBreaker} per gateway name.
 *
 * <h3>Why per-gateway isolation matters</h3>
 * A shared single circuit breaker means a failure burst on gateway A can trip the
 * breaker and block gateway B — which may be perfectly healthy.  This registry gives
 * every gateway its own independent failure window, OPEN/HALF_OPEN state, and metric tags.
 *
 * <h3>Configuration (same thresholds for all gateways)</h3>
 * <ul>
 *   <li>Failure rate ≥ 50% over a 10-call sliding window → OPEN</li>
 *   <li>Minimum 5 calls before the rate is evaluated</li>
 *   <li>OPEN waits 30 s before HALF_OPEN probing</li>
 *   <li>3 probe calls in HALF_OPEN; all must succeed → CLOSED</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PerGatewayCircuitBreakerRegistry {

    private static final String CB_CALLS_METRIC = "dunning.gateway.cb.calls.total";

    private final MeterRegistry            meterRegistry;
    private final CircuitBreakerProperties cbProperties;
    private final ConcurrentHashMap<String, CircuitBreaker> registry = new ConcurrentHashMap<>();

    /**
     * Returns the circuit breaker for the given gateway, creating it on first access.
     *
     * @param gatewayName canonical gateway name (e.g. {@code "stripe"}, {@code "braintree"})
     */
    public CircuitBreaker getOrCreate(String gatewayName) {
        return registry.computeIfAbsent(gatewayName, this::buildCircuitBreaker);
    }

    /**
     * Returns the current state of the named gateway's circuit breaker,
     * or {@code CircuitBreaker.State.CLOSED} if no CB exists yet for this gateway.
     */
    public CircuitBreaker.State getState(String gatewayName) {
        CircuitBreaker cb = registry.get(gatewayName);
        return cb != null ? cb.getState() : CircuitBreaker.State.CLOSED;
    }

    /** How many circuit breakers are currently managed. */
    public int size() {
        return registry.size();
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private CircuitBreaker buildCircuitBreaker(String gatewayName) {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(cbProperties.getFailureRateThresholdPct())
                .minimumNumberOfCalls(cbProperties.getMinimumNumberOfCalls())
                .slidingWindowSize(cbProperties.getSlidingWindowSize())
                .waitDurationInOpenState(
                        Duration.ofSeconds(cbProperties.getWaitDurationInOpenStateSeconds()))
                .permittedNumberOfCallsInHalfOpenState(
                        cbProperties.getPermittedCallsInHalfOpenState())
                .recordExceptions(Exception.class)
                .build();

        CircuitBreaker cb = CircuitBreaker.of("dunningGateway-" + gatewayName, config);

        cb.getEventPublisher().onStateTransition(event -> {
            String fromState = event.getStateTransition().getFromState().name();
            String toState   = event.getStateTransition().getToState().name();
            log.warn("[dunning-cb][{}] state transition: {} → {}", gatewayName, fromState, toState);
            meterRegistry.counter(CB_CALLS_METRIC,
                    "gateway", gatewayName,
                    "from_state", fromState,
                    "to_state", toState).increment();
        });

        log.info("[dunning-cb] Created circuit breaker for gateway '{}'", gatewayName);
        return cb;
    }
}
