package com.firstclub.events.schema;

/**
 * Defines the direction(s) of schema compatibility required between stored event
 * payloads and the current schema class used by consumers.
 *
 * <ul>
 *   <li>{@link #BACKWARD} — new schema can read data written with the old schema.
 *       New consumers can read old messages.  New fields must be optional (nullable).
 *       No field removals permitted without a default.</li>
 *   <li>{@link #FORWARD} — old schema can read data written with the new schema.
 *       Old consumers can still read new messages.  New fields must be ignorable by
 *       old consumers.</li>
 *   <li>{@link #FULL} — both {@link #BACKWARD} and {@link #FORWARD} compatibility
 *       are required simultaneously.  The safest migration path.</li>
 * </ul>
 */
public enum SchemaCompatibilityRule {
    BACKWARD,
    FORWARD,
    FULL
}
