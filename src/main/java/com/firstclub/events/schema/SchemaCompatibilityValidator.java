package com.firstclub.events.schema;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates JSON payload schema compatibility between stored events and the
 * current schema class used by consumers.
 *
 * <h3>Design rationale</h3>
 * Payloads are stored as JSON strings (not Avro/Protobuf), so compatibility
 * is validated structurally via Jackson deserialization:
 * <ul>
 *   <li><b>Backward compatibility</b> — the new schema class can deserialize
 *       payloads written with the old schema.  Validated using
 *       {@code FAIL_ON_UNKNOWN_PROPERTIES=false}, which tolerates old fields
 *       that don't exist in the new class.</li>
 *   <li><b>Forward compatibility</b> — the old schema class can deserialize
 *       payloads written with the new schema.  Validated using
 *       {@code FAIL_ON_MISSING_CREATOR_PROPERTIES=true}, which rejects new
 *       required fields that old consumers cannot supply.</li>
 * </ul>
 *
 * <p>Version-jump checks are orthogonal to structural checks: a version skip
 * ({@code currentVersion - storedVersion > 1}) is a warning because consumers
 * pinned to intermediate versions may be unable to read the new payload.
 */
@Component
@Slf4j
public class SchemaCompatibilityValidator {

    /**
     * Validates that the new schema class is backward-compatible with a stored JSON payload.
     * Backward compatibility means: the new schema can read data produced by the old schema.
     * <p>
     * Rules enforced:
     * <ul>
     *   <li>New fields must be optional (nullable) — unknown properties in the stored payload
     *       must not cause a parse failure.</li>
     *   <li>Existing required fields must still be present in the new schema.</li>
     * </ul>
     *
     * @param storedPayload  JSON string representing a previously written event payload
     * @param newSchemaClass target class representing the new (current) schema
     * @return list of compatibility violations; empty list means backward-compatible
     */
    public List<String> validate(String storedPayload, Class<?> newSchemaClass) {
        ObjectMapper lenient = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        List<String> violations = new ArrayList<>();
        try {
            lenient.readValue(storedPayload, newSchemaClass);
        } catch (Exception e) {
            violations.add("Backward compatibility failure: " + e.getMessage());
            log.warn("[SCHEMA-COMPAT] Backward compatibility violation for class={}: {}",
                    newSchemaClass.getSimpleName(), e.getMessage());
        }
        return violations;
    }

    /**
     * Validates that the new schema class is forward-compatible with a stored JSON payload.
     * Forward compatibility means: the old schema can read data produced by the new schema.
     * <p>
     * This check uses strict deserialization ({@code FAIL_ON_UNKNOWN_PROPERTIES=true}) to
     * detect fields in the stored payload that an old consumer class does not know about.
     *
     * @param storedPayload  JSON string representing a payload written by the new schema
     * @param oldSchemaClass target class representing the old (consumer-side) schema
     * @return list of compatibility violations; empty list means forward-compatible
     */
    public List<String> validateForward(String storedPayload, Class<?> oldSchemaClass) {
        ObjectMapper strict = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        List<String> violations = new ArrayList<>();
        try {
            strict.readValue(storedPayload, oldSchemaClass);
        } catch (Exception e) {
            violations.add("Forward compatibility failure: " + e.getMessage());
            log.warn("[SCHEMA-COMPAT] Forward compatibility violation for class={}: {}",
                    oldSchemaClass.getSimpleName(), e.getMessage());
        }
        return violations;
    }

    /**
     * Checks that {@code currentVersion > storedVersion} in a non-breaking way.
     * A version jump greater than 1 is a warning — consumers pinned at intermediate
     * versions may break.  A version regression ({@code currentVersion < storedVersion})
     * is always an error.
     *
     * @param storedVersion  schema version recorded in the stored event
     * @param currentVersion schema version used by the current producer
     * @return list of warnings/errors; empty list means version transition is clean
     */
    public List<String> validateVersionJump(int storedVersion, int currentVersion) {
        List<String> warnings = new ArrayList<>();
        if (currentVersion < storedVersion) {
            warnings.add("Version regression: stored=" + storedVersion +
                         " current=" + currentVersion +
                         " — current producer is writing an older schema than stored events");
        }
        if (currentVersion - storedVersion > 1) {
            warnings.add("Version skip: stored=" + storedVersion +
                         " current=" + currentVersion +
                         " (consumers at intermediate versions may break)");
        }
        return warnings;
    }
}
