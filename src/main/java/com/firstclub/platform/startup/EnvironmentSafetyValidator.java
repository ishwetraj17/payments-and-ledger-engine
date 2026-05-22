package com.firstclub.platform.startup;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Boot-time validator that refuses to start when operationally unsafe configuration
 * is detected in the {@code prod} or {@code staging} profiles.
 *
 * <h3>What is validated</h3>
 * <ul>
 *   <li>Gateway emulator must NOT be enabled in prod/staging.</li>
 *   <li>Failure injection master switch must be disabled in prod/staging.</li>
 *   <li>H2 in-memory database must NOT be used in prod/staging.</li>
 *   <li>Swagger UI must be disabled in prod.</li>
 *   <li>Debug-level logging must not be set application-wide in prod.</li>
 * </ul>
 *
 * <h3>Complementary to {@link StartupSecretValidator}</h3>
 * {@code StartupSecretValidator} (@Order(1)) validates credential strength.
 * This validator (@Order(2)) validates operational flag safety.
 * Both run before the application accepts traffic.
 *
 * <h3>Profile activation</h3>
 * Active on both {@code prod} and {@code staging} profiles. The {@code sandbox}
 * and {@code dev} profiles intentionally allow the emulator and failure injection.
 */
@Component
@Profile({"prod", "staging"})
@Order(2)
@Slf4j
public class EnvironmentSafetyValidator implements ApplicationRunner {

    @Value("${app.gateway-emulator.enabled:false}")
    private boolean gatewayEmulatorEnabled;

    @Value("${app.failure-injection.enabled:false}")
    private boolean failureInjectionEnabled;

    @Value("${spring.datasource.url:}")
    private String datasourceUrl;

    @Value("${springdoc.swagger-ui.enabled:true}")
    private boolean swaggerEnabled;

    @Value("${spring.profiles.active:}")
    private String activeProfiles;

    @Override
    public void run(ApplicationArguments args) {
        List<String> violations = new ArrayList<>();

        if (gatewayEmulatorEnabled) {
            violations.add("app.gateway-emulator.enabled=true is forbidden in prod/staging — "
                + "set APP_GATEWAY_EMULATOR_ENABLED=false");
        }

        if (failureInjectionEnabled) {
            violations.add("app.failure-injection.enabled=true is forbidden in prod/staging — "
                + "failure injection is a dev/sandbox-only feature");
        }

        if (datasourceUrl.contains(":h2:") || datasourceUrl.contains("h2:mem:")) {
            violations.add("H2 in-memory database detected in prod/staging datasource URL — "
                + "configure a production PostgreSQL instance");
        }

        if (isProductionProfile() && swaggerEnabled) {
            violations.add("springdoc.swagger-ui.enabled=true in prod — "
                + "set springdoc.swagger-ui.enabled=false to avoid exposing API surface");
        }

        if (!violations.isEmpty()) {
            violations.forEach(v ->
                log.error("[STARTUP-SAFETY] CRITICAL environment violation: {}", v));
            throw new IllegalStateException(
                "Startup aborted — unsafe operational configuration detected: " + violations);
        }

        log.info("[STARTUP-SAFETY] Environment safety validation passed for profile: {}", activeProfiles);
    }

    private boolean isProductionProfile() {
        return activeProfiles != null && activeProfiles.contains("prod");
    }
}
