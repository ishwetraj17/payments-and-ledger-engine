package com.firstclub.payments.dlq;

/**
 * Coarse classification of why a message landed in the dead-letter queue.
 *
 * <p>Used by {@link PoisonMessageClassifier} to categorise DLQ entries based on
 * the error message text.  The classification drives retry strategy:
 * <ul>
 *   <li>{@link #TRANSIENT} — safe to auto-retry, likely self-heals.</li>
 *   <li>{@link #PERMANENT} — requires operator intervention (data fix or schema migration).</li>
 *   <li>{@link #BUSINESS_REJECTED} — rejected by business logic; ops review required.</li>
 *   <li>{@link #EXTERNAL_DEPENDENCY} — third-party error; rate-limited or delayed retry.</li>
 *   <li>{@link #UNKNOWN} — unclassified; default for new entries.</li>
 * </ul>
 */
public enum DlqFailureClass {

    /** Network timeout, DB lock contention — safe to auto-retry. */
    TRANSIENT,

    /** JSON deserialization failure, constraint violation — manual fix required. */
    PERMANENT,

    /** Gateway 400, validation failure — operations review required. */
    BUSINESS_REJECTED,

    /** Third-party 500 or 503 — delayed retry appropriate. */
    EXTERNAL_DEPENDENCY,

    /** Unclassified. Default for all new DLQ entries until reclassified. */
    UNKNOWN
}
