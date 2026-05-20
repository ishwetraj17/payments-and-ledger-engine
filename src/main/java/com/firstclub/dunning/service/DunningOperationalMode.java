package com.firstclub.dunning.service;

/**
 * Operational mode for the V1 dunning scheduler.
 *
 * <h3>Invariant protected</h3>
 * <p>The gateway's effective throughput capacity must never be exceeded during degraded
 * conditions.  The mode is computed per scheduler cycle from real-time health signals
 * (gateway failure rate, circuit breaker state, queue depth) and caps the number of
 * attempts processed in each cycle proportionally to observed health.
 *
 * <h3>Mode definitions</h3>
 * <ul>
 *   <li>{@link #NORMAL} — full capacity; all due SCHEDULED and crash-recovery IN_PROGRESS
 *       attempts are processed up to {@code MAX_BATCH_SIZE}.</li>
 *   <li>{@link #THROTTLED} — reduced capacity; batch capped at 25 to give a degraded
 *       gateway time to recover without being further overloaded.</li>
 *   <li>{@link #SAFE} — crash-recovery only; new SCHEDULED attempts are skipped entirely.
 *       Only IN_PROGRESS crash-recovery attempts (which avoid a fresh gateway call for
 *       idempotent replays) are processed.  Used when failure rate is severe or the
 *       circuit breaker signals sustained outage.</li>
 * </ul>
 */
public enum DunningOperationalMode {

    /** Full-capacity processing of all due SCHEDULED and crash-recovery attempts. */
    NORMAL(100, "normal"),

    /** Reduced-batch processing; new SCHEDULED attempts processed at reduced rate. */
    THROTTLED(25, "throttled"),

    /** Crash-recovery IN_PROGRESS attempts only; all new SCHEDULED attempts skipped. */
    SAFE(10, "safe");

    /** Maximum number of attempts to process in a single scheduler cycle in this mode. */
    public final int maxBatchSize;

    /** Short code emitted with the {@code dunning_operational_mode} gauge. */
    public final String modeCode;

    DunningOperationalMode(int maxBatchSize, String modeCode) {
        this.maxBatchSize = maxBatchSize;
        this.modeCode     = modeCode;
    }
}
