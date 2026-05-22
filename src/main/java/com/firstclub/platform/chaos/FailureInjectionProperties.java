package com.firstclub.platform.chaos;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for the failure injection framework.
 *
 * <p>All properties default to the safest value (0 / false / disabled).
 * Properties are only effective when {@link FailureInjectionService} is active,
 * which requires {@code @Profile("!prod")}.
 *
 * <h3>Example (application-sandbox.properties)</h3>
 * <pre>
 * app.failure-injection.enabled=true
 * app.failure-injection.gateway-timeout-rate-pct=15
 * app.failure-injection.gateway-latency-ms=500
 * </pre>
 */
@Component
@Profile("!prod")
@ConfigurationProperties(prefix = "app.failure-injection")
@Getter
@Setter
public class FailureInjectionProperties {

    /** Master switch — must be true for any injection to fire. */
    private boolean enabled = false;

    /**
     * Percentage (0–100) of gateway calls that will be injected with a TIMEOUT outcome.
     * Only effective when {@code enabled=true}.
     */
    private int gatewayTimeoutRatePct = 0;

    /**
     * Percentage (0–100) of gateway calls that will be injected with a hard FAILURE outcome.
     */
    private int gatewayFailureRatePct = 0;

    /**
     * Artificial latency in milliseconds added to gateway calls.
     * Combined with {@code gatewayTimeoutRatePct} to simulate slow gateways.
     */
    private int gatewayLatencyMs = 0;

    /**
     * Percentage (0–100) of webhook ingest calls that will receive an invalid signature.
     */
    private int webhookInvalidSigRatePct = 0;

    /**
     * Percentage (0–100) of outbox handler invocations that will throw a transient exception.
     */
    private int outboxHandlerFailureRatePct = 0;

    /**
     * When true, Redis operations throw a connection exception (simulates Redis outage).
     */
    private boolean redisSimulatedUnavailable = false;

    /**
     * When true, DB pool metrics are artificially inflated to trigger pool pressure guard.
     */
    private boolean dbSimulatedPoolPressure = false;
}
