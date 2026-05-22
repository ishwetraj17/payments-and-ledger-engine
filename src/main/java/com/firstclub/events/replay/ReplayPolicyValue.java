package com.firstclub.events.replay;

/**
 * Enum representation of a replay policy value as stored in the {@code event_replay_policies} table.
 *
 * <p>Intentionally separate from {@link ReplayPolicy} so the DB-backed registry can be
 * converted without coupling the persistence layer to the domain enum.
 */
public enum ReplayPolicyValue {
    ALLOW,
    BLOCKED,
    IDEMPOTENT_ONLY
}
