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
 * Unit tests for {@link EnvironmentSafetyValidator}.
 */
@DisplayName("EnvironmentSafetyValidator — Unit Tests")
class EnvironmentSafetyValidatorTest {

    private EnvironmentSafetyValidator validator;

    @BeforeEach
    void setUp() {
        validator = new EnvironmentSafetyValidator();
        // Configure safe defaults
        ReflectionTestUtils.setField(validator, "gatewayEmulatorEnabled", false);
        ReflectionTestUtils.setField(validator, "failureInjectionEnabled", false);
        ReflectionTestUtils.setField(validator, "datasourceUrl", "jdbc:postgresql://host:5432/db");
        ReflectionTestUtils.setField(validator, "swaggerEnabled", false);
        ReflectionTestUtils.setField(validator, "activeProfiles", "staging");
    }

    @Nested
    @DisplayName("Safe configuration passes")
    class SafeConfiguration {

        @Test
        @DisplayName("safe PostgreSQL staging config passes validation")
        void safeConfig_passes() {
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("swagger enabled in staging (not prod) passes")
        void swaggerInStaging_passes() {
            ReflectionTestUtils.setField(validator, "swaggerEnabled", true);
            ReflectionTestUtils.setField(validator, "activeProfiles", "staging");
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("Gateway emulator violations")
    class GatewayEmulatorViolations {

        @Test
        @DisplayName("gateway emulator enabled in staging throws")
        void gatewayEmulatorEnabled_throws() {
            ReflectionTestUtils.setField(validator, "gatewayEmulatorEnabled", true);
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("gateway-emulator.enabled=true is forbidden");
        }
    }

    @Nested
    @DisplayName("Failure injection violations")
    class FailureInjectionViolations {

        @Test
        @DisplayName("failure injection enabled in staging throws")
        void failureInjectionEnabled_throws() {
            ReflectionTestUtils.setField(validator, "failureInjectionEnabled", true);
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("failure-injection.enabled=true is forbidden");
        }
    }

    @Nested
    @DisplayName("H2 database violations")
    class H2DatabaseViolations {

        @Test
        @DisplayName("H2 mem datasource URL in staging throws")
        void h2MemDataSource_throws() {
            ReflectionTestUtils.setField(validator, "datasourceUrl",
                "jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1");
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("H2 in-memory database detected");
        }

        @Test
        @DisplayName("H2 file datasource URL also detected")
        void h2FileDatasource_throws() {
            ReflectionTestUtils.setField(validator, "datasourceUrl", "jdbc:h2:file:/data/test");
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("H2 in-memory database detected");
        }
    }

    @Nested
    @DisplayName("Swagger in production violation")
    class SwaggerInProdViolation {

        @Test
        @DisplayName("swagger enabled in prod profile throws")
        void swaggerEnabledInProd_throws() {
            ReflectionTestUtils.setField(validator, "activeProfiles", "prod");
            ReflectionTestUtils.setField(validator, "swaggerEnabled", true);
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("swagger-ui.enabled=true in prod");
        }

        @Test
        @DisplayName("swagger disabled in prod passes")
        void swaggerDisabledInProd_passes() {
            ReflectionTestUtils.setField(validator, "activeProfiles", "prod");
            ReflectionTestUtils.setField(validator, "swaggerEnabled", false);
            assertThatCode(() -> validator.run(new DefaultApplicationArguments()))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("Multiple violations reported together")
    class MultipleViolations {

        @Test
        @DisplayName("both emulator and failure injection violations in single exception")
        void multipleViolations_singleException() {
            ReflectionTestUtils.setField(validator, "gatewayEmulatorEnabled", true);
            ReflectionTestUtils.setField(validator, "failureInjectionEnabled", true);
            assertThatThrownBy(() -> validator.run(new DefaultApplicationArguments()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("gateway-emulator")
                    .hasMessageContaining("failure-injection");
        }
    }
}
