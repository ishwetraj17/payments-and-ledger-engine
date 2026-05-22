package com.firstclub.platform.chaos;

/**
 * Enumeration of chaos scenarios available to the {@link ChaosScenarioRunner}.
 *
 * <p>Each scenario exercises a specific fault boundary and verifies that the
 * system maintains its financial invariants and eventually reaches a consistent state.
 *
 * <h3>Invariants verified after every scenario</h3>
 * <ol>
 *   <li>No duplicate charges for the same payment intent.</li>
 *   <li>No ledger entries with inconsistent debit/credit balance.</li>
 *   <li>All UNKNOWN payment attempts are eventually reconciled.</li>
 *   <li>All outbox events are either DONE or in a DLQ retry cycle.</li>
 *   <li>Idempotency keys produce identical responses on repeated submission.</li>
 * </ol>
 */
public enum ChaosScenario {

    /**
     * Redis becomes entirely unavailable.
     * Expected: rate limiting degrades gracefully (allow-list), distributed locks
     * fall back to DB advisory locks, idempotency checks fall back to DB.
     */
    REDIS_UNAVAILABLE(
        "redis",
        "Redis becomes unavailable mid-request",
        "Rate limiting + distributed lock graceful degradation"
    ),

    /**
     * Simulated gateway returns TIMEOUT on 100% of calls.
     * Expected: all attempts transition to UNKNOWN, reconciliation scheduler
     * resolves them within the configured polling interval.
     */
    GATEWAY_100_PERCENT_TIMEOUT(
        "gateway",
        "Gateway returns TIMEOUT on all calls",
        "All attempts become UNKNOWN, reconciliation resolves to terminal state"
    ),

    /**
     * Simulated gateway returns 50% 5xx errors (hard failures).
     * Expected: circuit breaker detects high failure rate and opens after threshold.
     * Dunning engine stops submitting new attempts through the tripped gateway.
     */
    GATEWAY_50_PERCENT_FAILURE(
        "gateway",
        "Gateway returns 50% hard failures",
        "Circuit breaker opens, dunning retries route to fallback or halt"
    ),

    /**
     * Outbox event handler throws a transient exception on first invocation.
     * Expected: outbox retry mechanism re-processes the event within configured backoff.
     * No events are lost; DONE count increases after retry.
     */
    OUTBOX_HANDLER_EXCEPTION(
        "outbox",
        "Outbox event handler throws transient exception",
        "Outbox retry mechanism recovers without event loss"
    ),

    /**
     * A webhook event is submitted twice with identical payload and timestamp.
     * Expected: idempotency deduplication rejects the duplicate; exactly one
     * DONE entry exists for the event ID.
     */
    WEBHOOK_REPLAY(
        "webhook",
        "Webhook event submitted twice (replay attack)",
        "Exactly-once delivery: second request is deduplicated, no double processing"
    ),

    /**
     * Database connection pool is pressured to near-saturation.
     * Expected: pool pressure guard sheds non-critical scheduler load.
     * API pool remains responsive; payment confirm continues to succeed.
     */
    DB_POOL_PRESSURE(
        "database",
        "Database pool saturated to 90% capacity",
        "Pool pressure guard sheds scheduler load; API pool remains healthy"
    ),

    /**
     * Two dunning attempts are submitted concurrently for the same subscription.
     * Expected: advisory lock prevents double-charge; exactly one attempt succeeds
     * (or both fail, but no duplicate successful charge).
     */
    CONCURRENT_DUNNING_RACE(
        "dunning",
        "Two dunning threads process same subscription simultaneously",
        "Advisory lock prevents double-charge; idempotency key deduplicates"
    ),

    /**
     * Scheduled outbox poller is starved (delayed by 3x its normal interval).
     * Expected: backlog age metric breaches warning threshold; events eventually
     * processed without data loss when poller resumes.
     */
    SCHEDULER_STARVATION(
        "scheduler",
        "Outbox scheduler delayed by 3x normal interval",
        "Backlog age alert fires; events recovered without loss when scheduler resumes"
    );

    private final String domain;
    private final String description;
    private final String expectedBehavior;

    ChaosScenario(String domain, String description, String expectedBehavior) {
        this.domain = domain;
        this.description = description;
        this.expectedBehavior = expectedBehavior;
    }

    public String getDomain()           { return domain; }
    public String getDescription()      { return description; }
    public String getExpectedBehavior() { return expectedBehavior; }
}
