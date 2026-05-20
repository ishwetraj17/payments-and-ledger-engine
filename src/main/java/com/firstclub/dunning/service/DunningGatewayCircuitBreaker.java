package com.firstclub.dunning.service;

import com.firstclub.dunning.port.PaymentGatewayPort;
import com.firstclub.dunning.port.PaymentGatewayPort.ChargeOutcome;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Resilience4j circuit breaker guard for dunning gateway calls.
 *
 * <h3>Invariant protected</h3>
 * <p>The payment gateway has finite capacity and can enter a degraded state under load.
 * Without a circuit breaker, every in-flight dunning attempt during a gateway outage
 * produces a timeout, exhausting DB connections and blocking the scheduler.  The circuit
 * breaker detects the degraded state early and short-circuits subsequent attempts,
 * leaving them {@code IN_PROGRESS} with their lease until the gateway recovers.
 *
 * <h3>Failure mode eliminated</h3>
 * <p>Without this component, a gateway outage causes a cascade: all attempts in the
 * scheduler batch block waiting for the gateway timeout, the scheduler thread pool
 * saturates, and the lease-less attempt claims stack up.  With the circuit breaker,
 * the scheduler drains fast (rejected attempts are no-ops) and resumes normally after
 * the {@code waitDurationInOpenState} window.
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
 * directly, allowing unit tests to inject a specific state (OPEN, HALF_OPEN, etc.)
 * without relying on a {@code CircuitBreakerRegistry} bean.
 */
@Component
@Slf4j
public class DunningGatewayCircuitBreaker {

    private static final String CB_NAME = "dunningGateway";

    private final PaymentGatewayPort paymentGatewayPort;
    private final DunningMetrics     dunningMetrics;
    private final CircuitBreaker     circuitBreaker;

    public DunningGatewayCircuitBreaker(PaymentGatewayPort paymentGatewayPort,
                                         DunningMetrics dunningMetrics) {
        this(paymentGatewayPort, dunningMetrics, buildCircuitBreaker());
    }

    DunningGatewayCircuitBreaker(PaymentGatewayPort paymentGatewayPort,
                                  DunningMetrics dunningMetrics,
                                  CircuitBreaker circuitBreaker) {
        this.paymentGatewayPort = paymentGatewayPort;
        this.dunningMetrics     = dunningMetrics;
        this.circuitBreaker     = circuitBreaker;

        this.circuitBreaker.getEventPublisher().onStateTransition(event -> {
            String toState = event.getStateTransition().getToState().name();
            dunningMetrics.recordCircuitBreakerState(toState);
            log.warn("[dunning-cb] state transition: {} → {}",
                    event.getStateTransition().getFromState().name(), toState);
        });
    }

    /**
     * Charges the payment intent through the circuit breaker.
     *
     * @throws io.github.resilience4j.circuitbreaker.CallNotPermittedException when OPEN
     */
    public ChargeOutcome charge(Long piId, String idempotencyKey) {
        return circuitBreaker.executeSupplier(
                () -> paymentGatewayPort.charge(piId, idempotencyKey));
    }

    /** Returns the current circuit breaker state — used by observability metrics. */
    public CircuitBreaker.State getState() {
        return circuitBreaker.getState();
    }

    private static CircuitBreaker buildCircuitBreaker() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(50.0f)
                .minimumNumberOfCalls(5)
                .slidingWindowSize(10)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(Exception.class)
                .build();
        return CircuitBreaker.of(CB_NAME, config);
    }
}
