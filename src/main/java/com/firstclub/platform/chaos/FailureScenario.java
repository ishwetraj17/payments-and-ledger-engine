package com.firstclub.platform.chaos;

/**
 * Enumeration of injectable failure scenarios for the chaos / failure-injection framework.
 *
 * <p>Each constant represents a distinct fault category that can be probabilistically or
 * deterministically activated via {@link FailureInjectionService}.
 *
 * <h3>Production safety</h3>
 * {@link FailureInjectionService} is annotated {@code @Profile("!prod")}, so this enum is
 * never activated against production traffic regardless of property values.
 */
public enum FailureScenario {

    /**
     * Gateway call returns a simulated timeout ({@link com.firstclub.payments.gateway.GatewayResultStatus#TIMEOUT}).
     * The payment outcome is UNKNOWN — the async reconciliation scheduler must resolve it.
     */
    GATEWAY_TIMEOUT("payments.gateway", "Gateway timeout — UNKNOWN outcome injected"),

    /**
     * Gateway call returns a hard failure ({@link com.firstclub.payments.gateway.GatewayResultStatus#FAILED}).
     * Simulates a deterministic decline (e.g. card_declined, do_not_honor).
     */
    GATEWAY_FAILURE("payments.gateway", "Gateway hard failure — FAILED outcome injected"),

    /**
     * Gateway call is artificially delayed by {@code app.failure-injection.gateway-latency-ms}.
     * Useful for verifying that timeout detection and circuit breaker thresholds fire correctly.
     */
    GATEWAY_LATENCY("payments.gateway", "Artificial gateway latency injected"),

    /**
     * Incoming webhook signature validation is forced to fail.
     * Tests that the webhook handler correctly rejects stale/tampered events.
     */
    WEBHOOK_INVALID_SIGNATURE("webhook", "Invalid webhook signature injected"),

    /**
     * Outbox event handler throws a transient exception.
     * Verifies that the retry + DLQ mechanism correctly handles handler failures.
     */
    OUTBOX_HANDLER_FAILURE("outbox", "Outbox handler transient failure injected"),

    /**
     * Redis operations fail with a connection exception.
     * Verifies graceful degradation (rate limiting, distributed locks) when Redis is unavailable.
     */
    REDIS_UNAVAILABLE("redis", "Simulated Redis unavailable"),

    /**
     * Database connection pool is simulated as saturated.
     * Triggers the pool pressure guard and verifies scheduler back-off.
     */
    DB_POOL_PRESSURE("database", "Simulated DB pool pressure");

    private final String domain;
    private final String description;

    FailureScenario(String domain, String description) {
        this.domain = domain;
        this.description = description;
    }

    public String getDomain() { return domain; }
    public String getDescription() { return description; }
}
