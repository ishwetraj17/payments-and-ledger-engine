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
import java.util.Set;

/**
 * Boot-time validator that refuses to start in the {@code prod} profile when
 * credentials still hold known dev-default values.
 *
 * <h3>Secrets validated</h3>
 * <ul>
 *   <li>{@code payments.webhook.secret} — must not be the dev placeholder and
 *       must be at least {@value MIN_WEBHOOK_SECRET_LENGTH} characters long.</li>
 *   <li>{@code app.jwt.secret} — must not be the dev placeholder and must be
 *       at least {@value MIN_JWT_SECRET_LENGTH} characters long.</li>
 * </ul>
 *
 * <h3>Failure behaviour</h3>
 * Any violation logs a {@code CRITICAL} error and throws {@link IllegalStateException},
 * aborting startup before the application accepts traffic.
 *
 * <h3>Profile activation</h3>
 * Activated only on {@code prod} profile via {@link Profile @Profile("prod")}.
 * Unit tests use {@code test} or {@code local} profiles and are unaffected.
 */
@Component
@Profile("prod")
@Order(1)
@Slf4j
public class StartupSecretValidator implements ApplicationRunner {

    static final int MIN_WEBHOOK_SECRET_LENGTH = 32;
    static final int MIN_JWT_SECRET_LENGTH     = 64;

    private static final Set<String> DEV_WEBHOOK_SECRETS = Set.of(
            "dev-only-webhook-secret-change-in-prod",
            "changeme",
            "secret",
            "test"
    );

    private static final Set<String> DEV_JWT_SECRETS = Set.of(
            // Base64("changemeinproduction-this-is-a-dev-only-secret-key!")
            "Y2hhbmdlbWVpbnByb2R1Y3Rpb24tdGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1rZXkh",
            "changeme",
            "secret",
            "test"
    );

    @Value("${payments.webhook.secret}")
    private String webhookSecret;

    @Value("${app.jwt.secret}")
    private String jwtSecret;

    @Override
    public void run(ApplicationArguments args) {
        List<String> violations = new ArrayList<>();

        validateWebhookSecret(violations);
        validateJwtSecret(violations);

        if (!violations.isEmpty()) {
            violations.forEach(v -> log.error("[STARTUP-SECURITY] CRITICAL: {}", v));
            throw new IllegalStateException(
                    "Startup aborted — insecure credentials detected in prod profile: "
                    + violations);
        }

        log.info("[STARTUP-SECURITY] Secret validation passed — all credentials meet production standards");
    }

    // ── Validators ────────────────────────────────────────────────────────────

    private void validateWebhookSecret(List<String> violations) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            violations.add("payments.webhook.secret is empty — set WEBHOOK_SECRET environment variable");
            return;
        }
        if (DEV_WEBHOOK_SECRETS.contains(webhookSecret)) {
            violations.add("payments.webhook.secret is a known dev placeholder — set WEBHOOK_SECRET to a random value");
        }
        if (webhookSecret.length() < MIN_WEBHOOK_SECRET_LENGTH) {
            violations.add("payments.webhook.secret is too short ("
                    + webhookSecret.length() + " chars, minimum " + MIN_WEBHOOK_SECRET_LENGTH + ")");
        }
    }

    private void validateJwtSecret(List<String> violations) {
        if (jwtSecret == null || jwtSecret.isBlank()) {
            violations.add("app.jwt.secret is empty — set JWT_SECRET environment variable");
            return;
        }
        if (DEV_JWT_SECRETS.contains(jwtSecret)) {
            violations.add("app.jwt.secret is a known dev placeholder — set JWT_SECRET to a random value");
        }
        if (jwtSecret.length() < MIN_JWT_SECRET_LENGTH) {
            violations.add("app.jwt.secret is too short ("
                    + jwtSecret.length() + " chars, minimum " + MIN_JWT_SECRET_LENGTH + ")");
        }
    }
}
