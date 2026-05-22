package com.firstclub.platform.chaos;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link FailureInjectionController}.
 */
@DisplayName("FailureInjectionController — Unit Tests")
class FailureInjectionControllerTest {

    private FailureInjectionService service;
    private FailureInjectionController controller;

    @BeforeEach
    void setUp() {
        FailureInjectionProperties props = new FailureInjectionProperties();
        props.setEnabled(true);
        service = new FailureInjectionService(props, new SimpleMeterRegistry());
        service.init();
        controller = new FailureInjectionController(service);
    }

    @Nested
    @DisplayName("GET /internal/chaos/status")
    class GetStatus {

        @Test
        @DisplayName("returns 200 with status map")
        void returnsStatusMap() {
            ResponseEntity<Map<String, Object>> response = controller.getStatus();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsKey("enabled");
        }
    }

    @Nested
    @DisplayName("POST /internal/chaos/activate/{scenario}")
    class Activate {

        @Test
        @DisplayName("activates a valid scenario and returns 200")
        void activatesScenario() {
            ResponseEntity<Map<String, String>> response =
                controller.activate("GATEWAY_TIMEOUT");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody())
                .containsEntry("scenario", "GATEWAY_TIMEOUT")
                .containsEntry("status", "FORCE_ACTIVE");
            assertThat(service.shouldInject(FailureScenario.GATEWAY_TIMEOUT)).isTrue();
        }

        @Test
        @DisplayName("case-insensitive scenario name")
        void caseInsensitiveScenario() {
            ResponseEntity<Map<String, String>> response = controller.activate("gateway_timeout");
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        @Test
        @DisplayName("throws IllegalArgumentException for unknown scenario")
        void throwsForUnknownScenario() {
            assertThatThrownBy(() -> controller.activate("UNKNOWN_SCENARIO_XYZ"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown chaos scenario");
        }
    }

    @Nested
    @DisplayName("DELETE /internal/chaos/activate/{scenario}")
    class Deactivate {

        @Test
        @DisplayName("deactivates a forced scenario and returns 200")
        void deactivatesScenario() {
            controller.activate("GATEWAY_FAILURE");
            assertThat(service.shouldInject(FailureScenario.GATEWAY_FAILURE)).isTrue();

            ResponseEntity<Map<String, String>> response =
                controller.deactivate("GATEWAY_FAILURE");

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("status", "FORCE_INACTIVE");
            assertThat(service.shouldInject(FailureScenario.GATEWAY_FAILURE)).isFalse();
        }
    }

    @Nested
    @DisplayName("POST /internal/chaos/reset")
    class Reset {

        @Test
        @DisplayName("clears all forced overrides and returns CLEARED status")
        void resetsAllForces() {
            controller.activate("GATEWAY_TIMEOUT");
            controller.activate("REDIS_UNAVAILABLE");

            ResponseEntity<Map<String, String>> response = controller.reset();

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).containsEntry("status", "CLEARED");
            // After reset, 0% rate means no injection
            assertThat(service.shouldInject(FailureScenario.GATEWAY_TIMEOUT)).isFalse();
            assertThat(service.shouldInject(FailureScenario.REDIS_UNAVAILABLE)).isFalse();
        }
    }
}
