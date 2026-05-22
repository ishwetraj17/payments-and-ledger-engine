package com.firstclub.dunning.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Externalized configuration for per-gateway circuit breakers.
 *
 * <p>All dunning gateway circuit breakers share these thresholds by default.
 * Configure via {@code app.dunning.circuit-breaker.*} properties.
 */
@Component
@ConfigurationProperties(prefix = "app.dunning.circuit-breaker")
@Data
public class CircuitBreakerProperties {

    /** Failure rate threshold (%) that trips the breaker to OPEN. Default 50%. */
    private float failureRateThresholdPct = 50.0f;

    /** Minimum calls in the sliding window before the failure rate is evaluated. Default 5. */
    private int minimumNumberOfCalls = 5;

    /** Size of the sliding window used to evaluate the failure rate. Default 10. */
    private int slidingWindowSize = 10;

    /** How long the breaker stays OPEN before transitioning to HALF_OPEN. Default 30s. */
    private int waitDurationInOpenStateSeconds = 30;

    /** Number of probe calls allowed in HALF_OPEN state. All must succeed to close. Default 3. */
    private int permittedCallsInHalfOpenState = 3;
}
