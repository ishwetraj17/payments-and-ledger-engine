package com.firstclub.payments.dlq;

import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * Classifies dead-letter queue entries into coarse failure categories by
 * inspecting the error message text.
 *
 * <p>Classification rules are applied in priority order:
 * <ol>
 *   <li>Permanent — serialization and data-integrity exceptions that require human fixes.</li>
 *   <li>Transient — lock contention and network timeouts that are safe to auto-retry.</li>
 *   <li>Business rejected — HTTP 400 / validation rejections from downstream.</li>
 *   <li>External dependency — HTTP 500/503 from third-party services.</li>
 *   <li>Unknown — fallback when no pattern matches.</li>
 * </ol>
 */
@Service
public class PoisonMessageClassifier {

    private static final Set<String> PERMANENT_SUBSTRINGS = Set.of(
            "JsonParseException",
            "MismatchedInputException",
            "UnrecognizedPropertyException",
            "ConstraintViolationException",
            "DataIntegrityViolationException"
    );

    private static final Set<String> TRANSIENT_SUBSTRINGS = Set.of(
            "LockAcquisitionException",
            "CannotAcquireLockException",
            "QueryTimeoutException",
            "SocketTimeoutException",
            "ConnectTimeoutException",
            "timeout"
    );

    /**
     * Classifies a DLQ failure.
     *
     * @param errorMessage the error string stored on the DLQ entry (may be null)
     * @param attemptCount number of delivery attempts made (reserved for future use)
     * @return the matching {@link DlqFailureClass}; never null
     */
    public DlqFailureClass classify(String errorMessage, int attemptCount) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return DlqFailureClass.UNKNOWN;
        }

        String lower = errorMessage.toLowerCase();

        if (PERMANENT_SUBSTRINGS.stream().anyMatch(s -> lower.contains(s.toLowerCase()))) {
            return DlqFailureClass.PERMANENT;
        }

        if (TRANSIENT_SUBSTRINGS.stream().anyMatch(s -> lower.contains(s.toLowerCase()))) {
            return DlqFailureClass.TRANSIENT;
        }

        if (lower.contains("400") || lower.contains("bad request") || lower.contains("validation")) {
            return DlqFailureClass.BUSINESS_REJECTED;
        }

        if (lower.contains("500") || lower.contains("service unavailable") || lower.contains("503")) {
            return DlqFailureClass.EXTERNAL_DEPENDENCY;
        }

        return DlqFailureClass.UNKNOWN;
    }
}
