package com.firstclub.payments.dlq;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link PoisonMessageClassifier}.
 * No Spring context — plain instantiation.
 */
@DisplayName("PoisonMessageClassifier — Unit Tests")
class PoisonMessageClassifierTest {

    private final PoisonMessageClassifier classifier = new PoisonMessageClassifier();

    // ── Permanent classification ──────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "com.fasterxml.jackson.core.JsonParseException: Unexpected token",
            "MismatchedInputException: expected String got null",
            "UnrecognizedPropertyException: field 'foo' not known",
            "ConstraintViolationException: column 'merchant_id' cannot be null",
            "DataIntegrityViolationException: duplicate key value violates unique constraint"
    })
    @DisplayName("permanent classification — known serialization and data-integrity exceptions")
    void testPermanentClassification(String errorMessage) {
        DlqFailureClass result = classifier.classify(errorMessage, 3);
        assertThat(result).isEqualTo(DlqFailureClass.PERMANENT);
    }

    // ── Transient classification ──────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(strings = {
            "LockAcquisitionException: could not obtain lock",
            "CannotAcquireLockException: Lock wait timeout exceeded",
            "QueryTimeoutException: statement timeout after 5000ms",
            "SocketTimeoutException: read timed out",
            "ConnectTimeoutException: connection timed out",
            "Connection pool timeout: no available connection"
    })
    @DisplayName("transient classification — lock contention and timeout errors")
    void testTransientClassification(String errorMessage) {
        DlqFailureClass result = classifier.classify(errorMessage, 1);
        assertThat(result).isEqualTo(DlqFailureClass.TRANSIENT);
    }

    // ── Business rejected classification ─────────────────────────────────────

    @Test
    @DisplayName("business rejected — HTTP 400 gateway response")
    void testBusinessRejected_400Error() {
        DlqFailureClass result = classifier.classify(
                "Gateway returned 400 Bad Request: invalid card number", 2);
        assertThat(result).isEqualTo(DlqFailureClass.BUSINESS_REJECTED);
    }

    @Test
    @DisplayName("business rejected — validation keyword in error")
    void testBusinessRejected_validationError() {
        DlqFailureClass result = classifier.classify(
                "Validation failed: amount must be positive", 1);
        assertThat(result).isEqualTo(DlqFailureClass.BUSINESS_REJECTED);
    }

    @Test
    @DisplayName("business rejected — bad request keyword")
    void testBusinessRejected_badRequest() {
        DlqFailureClass result = classifier.classify(
                "Bad Request: missing required field 'currency'", 1);
        assertThat(result).isEqualTo(DlqFailureClass.BUSINESS_REJECTED);
    }

    // ── External dependency classification ───────────────────────────────────

    @Test
    @DisplayName("external dependency — HTTP 500 from third-party")
    void testExternalDependency_500Error() {
        DlqFailureClass result = classifier.classify(
                "Payment gateway returned 500 Internal Server Error", 2);
        assertThat(result).isEqualTo(DlqFailureClass.EXTERNAL_DEPENDENCY);
    }

    @Test
    @DisplayName("external dependency — service unavailable")
    void testExternalDependency_serviceUnavailable() {
        DlqFailureClass result = classifier.classify(
                "Service Unavailable: the upstream processor is down", 3);
        assertThat(result).isEqualTo(DlqFailureClass.EXTERNAL_DEPENDENCY);
    }

    @Test
    @DisplayName("external dependency — 503 in error message")
    void testExternalDependency_503() {
        // Note: "503" without "timeout" keyword — transient pattern must not match
        DlqFailureClass result = classifier.classify("Upstream responded with 503 Service Unavailable", 1);
        assertThat(result).isEqualTo(DlqFailureClass.EXTERNAL_DEPENDENCY);
    }

    // ── Unknown classification ────────────────────────────────────────────────

    @Test
    @DisplayName("unknown — no matching pattern in error message")
    void testUnknown_noMatchingPattern() {
        DlqFailureClass result = classifier.classify(
                "Something went wrong in the payment pipeline", 2);
        assertThat(result).isEqualTo(DlqFailureClass.UNKNOWN);
    }

    @Test
    @DisplayName("unknown — null error message returns UNKNOWN")
    void testUnknown_nullMessage() {
        DlqFailureClass result = classifier.classify(null, 0);
        assertThat(result).isEqualTo(DlqFailureClass.UNKNOWN);
    }

    @Test
    @DisplayName("unknown — blank error message returns UNKNOWN")
    void testUnknown_blankMessage() {
        DlqFailureClass result = classifier.classify("   ", 0);
        assertThat(result).isEqualTo(DlqFailureClass.UNKNOWN);
    }

    // ── Priority ordering ─────────────────────────────────────────────────────

    @Test
    @DisplayName("permanent takes priority over transient — ConstraintViolation with timeout in message")
    void testPriorityOrdering_permanentBeforeTransient() {
        // ConstraintViolationException contains "timeout" as a substring? No, but let's
        // test a case where permanent pattern appears first
        DlqFailureClass result = classifier.classify(
                "Caused by: ConstraintViolationException: timeout field null", 2);
        assertThat(result).isEqualTo(DlqFailureClass.PERMANENT);
    }
}
