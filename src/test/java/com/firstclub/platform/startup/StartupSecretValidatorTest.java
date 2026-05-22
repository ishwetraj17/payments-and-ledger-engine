package com.firstclub.platform.startup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link StartupSecretValidator}.
 *
 * <p>Tests instantiate the validator directly to avoid loading a full Spring context.
 * The {@code @Profile("prod")} annotation is not evaluated in these unit tests.
 */
@DisplayName("StartupSecretValidator — Unit Tests")
class StartupSecretValidatorTest {

    private StartupSecretValidator validator;

    @BeforeEach
    void setUp() {
        validator = new StartupSecretValidator();
    }

    private void configure(String webhookSecret, String jwtSecret) {
        ReflectionTestUtils.setField(validator, "webhookSecret", webhookSecret);
        ReflectionTestUtils.setField(validator, "jwtSecret", jwtSecret);
    }

    private static String strongWebhookSecret() {
        return "A".repeat(StartupSecretValidator.MIN_WEBHOOK_SECRET_LENGTH);
    }

    private static String strongJwtSecret() {
        return "B".repeat(StartupSecretValidator.MIN_JWT_SECRET_LENGTH);
    }

    // ── Happy path ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Valid production credentials")
    class ValidCredentials {

        @Test
        @DisplayName("strong secrets pass validation without throwing")
        void strongSecrets_passValidation() {
            configure(strongWebhookSecret(), strongJwtSecret());
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("webhook secret at minimum length passes")
        void webhookAtMinLength_passes() {
            configure("A".repeat(StartupSecretValidator.MIN_WEBHOOK_SECRET_LENGTH), strongJwtSecret());
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("JWT secret at minimum length passes")
        void jwtAtMinLength_passes() {
            configure(strongWebhookSecret(), "Z".repeat(StartupSecretValidator.MIN_JWT_SECRET_LENGTH));
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }
    }

    // ── Webhook secret violations ──────────────────────────────────────────────

    @Nested
    @DisplayName("Webhook secret violations")
    class WebhookSecretViolations {

        @Test
        @DisplayName("dev placeholder webhook secret throws")
        void devPlaceholderWebhook_throws() {
            configure("dev-only-webhook-secret-change-in-prod", strongJwtSecret());
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("known dev placeholder");
        }

        @Test
        @DisplayName("webhook secret too short throws")
        void shortWebhookSecret_throws() {
            configure("too-short", strongJwtSecret());
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("too short");
        }

        @Test
        @DisplayName("empty webhook secret throws")
        void emptyWebhookSecret_throws() {
            configure("", strongJwtSecret());
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("null webhook secret throws")
        void nullWebhookSecret_throws() {
            configure(null, strongJwtSecret());
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // ── JWT secret violations ──────────────────────────────────────────────────

    @Nested
    @DisplayName("JWT secret violations")
    class JwtSecretViolations {

        @Test
        @DisplayName("dev placeholder JWT secret throws")
        void devPlaceholderJwt_throws() {
            configure(strongWebhookSecret(),
                    "Y2hhbmdlbWVpbnByb2R1Y3Rpb24tdGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1rZXkh");
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("known dev placeholder");
        }

        @Test
        @DisplayName("JWT secret too short throws")
        void shortJwtSecret_throws() {
            configure(strongWebhookSecret(), "short");
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("too short");
        }

        @Test
        @DisplayName("null JWT secret throws")
        void nullJwtSecret_throws() {
            configure(strongWebhookSecret(), null);
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    // ── Multiple violations ────────────────────────────────────────────────────

    @Nested
    @DisplayName("Multiple violations")
    class MultipleViolations {

        @Test
        @DisplayName("both secrets bad — both reported in single exception")
        void bothSecretsBad_singleExceptionWithBoth() {
            configure("dev-only-webhook-secret-change-in-prod", "short");
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("insecure credentials detected");
        }
    }

    // ── Constants ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Constant bounds")
    class ConstantBounds {

        @Test
        @DisplayName("MIN_WEBHOOK_SECRET_LENGTH is at least 32")
        void minWebhookLength_atLeast32() {
            assertThat(StartupSecretValidator.MIN_WEBHOOK_SECRET_LENGTH).isGreaterThanOrEqualTo(32);
        }

        @Test
        @DisplayName("MIN_JWT_SECRET_LENGTH is at least 64")
        void minJwtLength_atLeast64() {
            assertThat(StartupSecretValidator.MIN_JWT_SECRET_LENGTH).isGreaterThanOrEqualTo(64);
        }
    }

    // Suppress assertThat from static import
    private static <T> org.assertj.core.api.AbstractIntegerAssert<?> assertThat(int actual) {
        return org.assertj.core.api.Assertions.assertThat(actual);
    }
}
