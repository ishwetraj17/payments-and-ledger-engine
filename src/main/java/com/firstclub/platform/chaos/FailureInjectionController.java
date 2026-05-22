package com.firstclub.platform.chaos;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Internal admin endpoints for controlling the failure injection framework.
 *
 * <h3>Production safety</h3>
 * This controller is annotated {@code @Profile("!prod")} and will never be registered
 * in a production Spring context — the paths are physically unreachable.
 *
 * <h3>Endpoints</h3>
 * <ul>
 *   <li>{@code GET  /internal/chaos/status} — current injection configuration and forced overrides</li>
 *   <li>{@code POST /internal/chaos/activate/{scenario}} — force a scenario active</li>
 *   <li>{@code DELETE /internal/chaos/activate/{scenario}} — revert a scenario to probabilistic mode</li>
 *   <li>{@code POST /internal/chaos/reset} — clear all forced overrides</li>
 * </ul>
 *
 * <h3>Security</h3>
 * In sandbox/staging these endpoints should be secured via IP allow-list or internal
 * load-balancer rules. They are intentionally excluded from the Swagger UI.
 */
@RestController
@RequestMapping("/internal/chaos")
@Profile("!prod")
@RequiredArgsConstructor
@Slf4j
public class FailureInjectionController {

    private final FailureInjectionService injectionService;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        return ResponseEntity.ok(injectionService.getStatus());
    }

    @PostMapping("/activate/{scenario}")
    public ResponseEntity<Map<String, String>> activate(@PathVariable String scenario) {
        FailureScenario s = parseScenario(scenario);
        injectionService.forceActivate(s);
        log.warn("[CHAOS-ADMIN] Scenario force-activated via API: {}", s);
        return ResponseEntity.ok(Map.of(
            "scenario", s.name(),
            "status", "FORCE_ACTIVE",
            "description", s.getDescription()
        ));
    }

    @DeleteMapping("/activate/{scenario}")
    public ResponseEntity<Map<String, String>> deactivate(@PathVariable String scenario) {
        FailureScenario s = parseScenario(scenario);
        injectionService.forceDeactivate(s);
        log.info("[CHAOS-ADMIN] Scenario force-deactivated via API: {}", s);
        return ResponseEntity.ok(Map.of(
            "scenario", s.name(),
            "status", "FORCE_INACTIVE"
        ));
    }

    @PostMapping("/reset")
    public ResponseEntity<Map<String, String>> reset() {
        injectionService.clearForces();
        log.info("[CHAOS-ADMIN] All forced overrides cleared via API");
        return ResponseEntity.ok(Map.of("status", "CLEARED"));
    }

    private FailureScenario parseScenario(String scenario) {
        try {
            return FailureScenario.valueOf(scenario.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown chaos scenario: " + scenario
                + ". Valid values: " + java.util.Arrays.toString(FailureScenario.values()));
        }
    }
}
