package com.firstclub.payments.service;

import com.firstclub.platform.time.ClockService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;

import static com.firstclub.payments.service.WebhookFreshnessValidator.ValidationResult.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link WebhookFreshnessValidator}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("WebhookFreshnessValidator — Unit Tests")
class WebhookFreshnessValidatorTest {

    private static final String SECRET = "test-webhook-secret";
    private static final long NOW_EPOCH = 1_700_000_000L;
    private static final Instant NOW = Instant.ofEpochSecond(NOW_EPOCH);

    @Mock private ClockService clockService;

    private SimpleMeterRegistry registry;
    private WebhookSignatureService signatureService;
    private WebhookFreshnessValidator validator;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        signatureService = new WebhookSignatureService();
        ReflectionTestUtils.setField(signatureService, "secret", SECRET);

        when(clockService.now()).thenReturn(NOW);

        validator = new WebhookFreshnessValidator(signatureService, registry, clockService);
        ReflectionTestUtils.setField(validator, "toleranceSeconds", 300L);
        validator.init();
    }

    private String validHeader(String payload, long epochSeconds) {
        return validator.sign(payload, epochSeconds);
    }

    // ── Happy path ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Valid headers")
    class ValidHeaders {

        @Test
        @DisplayName("exact timestamp returns OK")
        void exactTimestamp_returnsOk() {
            String header = validHeader("payload-body", NOW_EPOCH);
            assertThat(validator.validate("payload-body", header)).isEqualTo(OK);
        }

        @Test
        @DisplayName("timestamp at window edge (±299s) returns OK")
        void timestampAtEdge_returnsOk() {
            String header = validHeader("body", NOW_EPOCH - 299);
            assertThat(validator.validate("body", header)).isEqualTo(OK);
        }

        @Test
        @DisplayName("future timestamp within tolerance returns OK")
        void futureTimestampWithinTolerance_returnsOk() {
            String header = validHeader("body", NOW_EPOCH + 100);
            assertThat(validator.validate("body", header)).isEqualTo(OK);
        }

        @Test
        @DisplayName("OK result increments ok counter")
        void ok_incrementsOkCounter() {
            String header = validHeader("body", NOW_EPOCH);
            validator.validate("body", header);

            assertThat(counter(WebhookFreshnessValidator.RESULT_OK)).isEqualTo(1.0);
        }
    }

    // ── Replay attack ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Replay attack prevention")
    class ReplayAttack {

        @Test
        @DisplayName("timestamp 301s old returns STALE")
        void oldTimestamp_returnsStale() {
            String header = validHeader("body", NOW_EPOCH - 301);
            assertThat(validator.validate("body", header)).isEqualTo(STALE);
        }

        @Test
        @DisplayName("timestamp at exactly tolerance boundary (300s) is accepted (> not >=)")
        void timestampAtBoundary_isAccepted() {
            String header = validHeader("body", NOW_EPOCH - 300);
            // ageSeconds = 300; condition is `> 300` which is false → OK
            assertThat(validator.validate("body", header)).isEqualTo(OK);
        }

        @Test
        @DisplayName("timestamp 1 hour old is always stale")
        void oneHourOld_returnsStale() {
            String header = validHeader("body", NOW_EPOCH - 3600);
            assertThat(validator.validate("body", header)).isEqualTo(STALE);
        }

        @Test
        @DisplayName("stale result increments stale counter")
        void stale_incrementsStaleCounter() {
            String header = validHeader("body", NOW_EPOCH - 400);
            validator.validate("body", header);

            assertThat(counter(WebhookFreshnessValidator.RESULT_STALE)).isEqualTo(1.0);
        }

        @Test
        @DisplayName("same valid header accepted once then stale after window passes")
        void sameHeader_afterWindowPasses_becomesStale() {
            long ts = NOW_EPOCH - 100;
            String header = validHeader("body", ts);

            // At NOW: age=100s → OK
            assertThat(validator.validate("body", header)).isEqualTo(OK);

            // Advance clock by 250 more seconds: age=350s → STALE
            when(clockService.now()).thenReturn(NOW.plusSeconds(250));
            assertThat(validator.validate("body", header)).isEqualTo(STALE);
        }
    }

    // ── Signature tampering ───────────────────────────────────────────────────

    @Nested
    @DisplayName("Signature tampering")
    class SignatureTampering {

        @Test
        @DisplayName("correct timestamp but wrong HMAC returns INVALID_SIGNATURE")
        void wrongHmac_returnsInvalidSig() {
            String header = "t=" + NOW_EPOCH + ",v1=deadbeef00000000000000000000000000000000000000000000000000000000";
            assertThat(validator.validate("payload", header)).isEqualTo(INVALID_SIGNATURE);
        }

        @Test
        @DisplayName("tampered payload returns INVALID_SIGNATURE")
        void tamperedPayload_returnsInvalidSig() {
            String header = validHeader("original-payload", NOW_EPOCH);
            assertThat(validator.validate("tampered-payload", header)).isEqualTo(INVALID_SIGNATURE);
        }

        @Test
        @DisplayName("INVALID_SIGNATURE increments invalid_sig counter")
        void invalidSig_incrementsCounter() {
            String header = "t=" + NOW_EPOCH + ",v1=0000000000000000000000000000000000000000000000000000000000000000";
            validator.validate("body", header);

            assertThat(counter(WebhookFreshnessValidator.RESULT_INVALID_SIG)).isEqualTo(1.0);
        }
    }

    // ── Malformed headers ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("Malformed headers")
    class MalformedHeaders {

        @Test
        @DisplayName("null header returns MALFORMED")
        void nullHeader_returnsMalformed() {
            assertThat(validator.validate("body", null)).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("blank header returns MALFORMED")
        void blankHeader_returnsMalformed() {
            assertThat(validator.validate("body", "   ")).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("header without t= field returns MALFORMED")
        void noTimestampField_returnsMalformed() {
            assertThat(validator.validate("body", "v1=abc123")).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("header without v1= field returns MALFORMED")
        void noHmacField_returnsMalformed() {
            assertThat(validator.validate("body", "t=" + NOW_EPOCH)).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("non-numeric timestamp returns MALFORMED")
        void nonNumericTimestamp_returnsMalformed() {
            assertThat(validator.validate("body", "t=not-a-number,v1=abc123")).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("null payload returns MALFORMED")
        void nullPayload_returnsMalformed() {
            assertThat(validator.validate(null, "t=123,v1=abc")).isEqualTo(MALFORMED);
        }

        @Test
        @DisplayName("malformed header increments malformed counter")
        void malformed_incrementsMalformedCounter() {
            validator.validate("body", "garbage-header");

            assertThat(counter(WebhookFreshnessValidator.RESULT_MALFORMED)).isEqualTo(1.0);
        }
    }

    // ── ValidationResult helpers ──────────────────────────────────────────────

    @Nested
    @DisplayName("ValidationResult.isValid()")
    class ValidationResultHelper {

        @Test
        @DisplayName("OK.isValid() returns true")
        void ok_isValid() { assertThat(OK.isValid()).isTrue(); }

        @Test
        @DisplayName("STALE.isValid() returns false")
        void stale_isNotValid() { assertThat(STALE.isValid()).isFalse(); }

        @Test
        @DisplayName("INVALID_SIGNATURE.isValid() returns false")
        void invalidSig_isNotValid() { assertThat(INVALID_SIGNATURE.isValid()).isFalse(); }

        @Test
        @DisplayName("MALFORMED.isValid() returns false")
        void malformed_isNotValid() { assertThat(MALFORMED.isValid()).isFalse(); }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private double counter(String result) {
        Counter c = registry.find(WebhookFreshnessValidator.METRIC_VALIDATION)
                .tag(WebhookFreshnessValidator.TAG_RESULT, result)
                .counter();
        return c != null ? c.count() : 0.0;
    }
}
