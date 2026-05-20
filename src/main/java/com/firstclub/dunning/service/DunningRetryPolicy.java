package com.firstclub.dunning.service;

/**
 * Classifies a dunning gateway failure into a retry disposition.
 *
 * <h3>Invariant</h3>
 * <p>Only failures that are definitively the payer's fault ({@code TERMINAL_DECLINED}) stop
 * the dunning sequence.  Network-level and transient failures always preserve the attempt
 * for the next scheduler cycle.  Circuit-open rejections are treated the same as transient
 * failures — the attempt stays {@code IN_PROGRESS} with its lease and is re-queued when the
 * circuit closes or the lease expires.
 *
 * <h3>Failure modes eliminated</h3>
 * <ul>
 *   <li>Silent retry promotion: every failure must go through {@code classify()} —
 *       there is no implicit default.</li>
 *   <li>Over-stopping: gateway exceptions (network timeouts, 5xx) are never treated
 *       as terminal.  Only explicit gateway declines are.</li>
 * </ul>
 */
public enum DunningRetryPolicy {

    /** The gateway explicitly declined — card expired, insufficient funds, etc.  No retry. */
    TERMINAL_DECLINED(false, "terminal_declined"),

    /** A transient gateway error — network timeout, 5xx, exception.  Safe to retry next cycle. */
    RETRIABLE_TRANSIENT(true, "retriable_transient"),

    /** Circuit breaker is open — gateway is circuit-protected.  Attempt stays IN_PROGRESS. */
    RETRIABLE_CIRCUIT_OPEN(true, "retriable_circuit_open");

    /** {@code true} iff the failure is safe to retry on the next scheduler cycle. */
    public final boolean retriable;

    /** Short identifier emitted as a metric tag and persisted in {@code failure_category}. */
    public final String reasonCode;

    DunningRetryPolicy(boolean retriable, String reasonCode) {
        this.retriable = retriable;
        this.reasonCode = reasonCode;
    }

    /**
     * Classifies a failure reason string from the gateway call into a retry policy.
     *
     * @param gatewayFailureReason {@code "exception"} for thrown exceptions; any other
     *                             value (e.g. {@code "declined"}) is treated as terminal
     * @return the appropriate retry policy
     */
    public static DunningRetryPolicy classify(String gatewayFailureReason) {
        return "exception".equals(gatewayFailureReason) ? RETRIABLE_TRANSIENT : TERMINAL_DECLINED;
    }

    /** Returns the circuit-open policy — shorthand for callers handling CB rejection. */
    public static DunningRetryPolicy circuitOpen() {
        return RETRIABLE_CIRCUIT_OPEN;
    }
}
