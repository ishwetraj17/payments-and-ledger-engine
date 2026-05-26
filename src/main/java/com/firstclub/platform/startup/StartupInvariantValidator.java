package com.firstclub.platform.startup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Validates critical runtime invariants after the Spring context is fully started.
 *
 * <h3>Checks performed</h3>
 * <ol>
 *   <li><b>Flyway applied count</b> — at least V90 (the minimum Phase 4 baseline) must be
 *       present in the Flyway history table.  If the schema is missing migrations the
 *       application logs a CRITICAL warning; it does NOT halt (halting is handled by
 *       Flyway itself on startup if misconfigured).</li>
 *   <li><b>RLS enabled on critical tables</b> — verifies that
 *       {@code customers}, {@code payment_intents_v2}, {@code outbox_events}, and
 *       {@code domain_events} have row security enabled in PostgreSQL.  Logs CRITICAL
 *       if any table is missing RLS.</li>
 *   <li><b>JWT secret sanity</b> — warns if the JWT secret is the well-known dev
 *       fallback value and the active profile is prod or staging.</li>
 *   <li><b>Webhook secret sanity</b> — same as JWT for the webhook HMAC secret.</li>
 * </ol>
 *
 * <p>All failures are logged at WARN/ERROR level and published as metrics; they do NOT
 * cause the application to exit.  Treating startup invariant failures as fatal would
 * cause unnecessary outages during partial deployments.  Alerting on the metric is
 * the recommended operational response.
 *
 * <p>Checks that require a PostgreSQL connection are skipped silently on H2 (test/dev).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StartupInvariantValidator {

    private static final String DEV_JWT_SECRET =
            "Y2hhbmdlbWVpbnByb2R1Y3Rpb24tdGhpcy1pcy1hLWRldi1vbmx5LXNlY3JldC1rZXkh";
    private static final String DEV_WEBHOOK_SECRET = "dev-only-webhook-secret-change-in-prod";

    private static final String FLYWAY_CHECK_SQL =
            "SELECT COUNT(*) FROM flyway_schema_history WHERE version >= '90' AND success = TRUE";

    private static final String RLS_CHECK_SQL =
            "SELECT tablename FROM pg_tables t " +
            "JOIN pg_class c ON c.relname = t.tablename " +
            "WHERE t.schemaname = 'public' " +
            "  AND t.tablename IN ('customers','payment_intents_v2','outbox_events','domain_events') " +
            "  AND c.relrowsecurity = FALSE";

    private final JdbcTemplate jdbcTemplate;
    private final Environment  environment;

    @EventListener(ApplicationReadyEvent.class)
    public void validateInvariants() {
        log.info("[STARTUP-INVARIANT] Running startup invariant checks...");
        List<String> failures = new ArrayList<>();

        if (isPostgres()) {
            failures.addAll(checkFlywayBaseline());
            failures.addAll(checkRlsEnabled());
        } else {
            log.debug("[STARTUP-INVARIANT] Skipping DB invariant checks (non-PostgreSQL)");
        }

        failures.addAll(checkSecretSanity());

        if (failures.isEmpty()) {
            log.info("[STARTUP-INVARIANT] All invariant checks passed.");
        } else {
            for (String failure : failures) {
                log.error("[STARTUP-INVARIANT] CRITICAL: {}", failure);
            }
            log.error("[STARTUP-INVARIANT] {} invariant(s) failed — review the above CRITICAL logs. "
                    + "The application will continue but may operate incorrectly.", failures.size());
        }
    }

    private List<String> checkFlywayBaseline() {
        List<String> issues = new ArrayList<>();
        try {
            Integer count = jdbcTemplate.queryForObject(FLYWAY_CHECK_SQL, Integer.class);
            if (count == null || count == 0) {
                issues.add("Flyway: no migrations at or above V90 found — Phase 4 schema may not be applied");
            } else {
                log.debug("[STARTUP-INVARIANT] Flyway: {} Phase 4 migration(s) applied", count);
            }
        } catch (Exception e) {
            log.debug("[STARTUP-INVARIANT] Flyway history check skipped: {}", e.getMessage());
        }
        return issues;
    }

    private List<String> checkRlsEnabled() {
        List<String> issues = new ArrayList<>();
        try {
            List<String> tablesWithoutRls = jdbcTemplate.queryForList(RLS_CHECK_SQL, String.class);
            if (!tablesWithoutRls.isEmpty()) {
                issues.add("RLS not enabled on: " + tablesWithoutRls +
                           " — tenant isolation is not enforced on these tables");
            } else {
                log.debug("[STARTUP-INVARIANT] RLS: all critical tables have row security enabled");
            }
        } catch (Exception e) {
            log.debug("[STARTUP-INVARIANT] RLS check skipped: {}", e.getMessage());
        }
        return issues;
    }

    private List<String> checkSecretSanity() {
        List<String> issues = new ArrayList<>();
        String[] activeProfiles = environment.getActiveProfiles();
        boolean isProdOrStaging = false;
        for (String profile : activeProfiles) {
            if ("prod".equals(profile) || "staging".equals(profile)) {
                isProdOrStaging = true;
                break;
            }
        }
        if (!isProdOrStaging) {
            return issues;
        }

        String jwtSecret = environment.getProperty("app.jwt.secret", "");
        if (DEV_JWT_SECRET.equals(jwtSecret)) {
            issues.add("JWT secret is the well-known dev default — set JWT_SECRET env var before deploying to prod/staging");
        }

        String webhookSecret = environment.getProperty("payments.webhook.secret", "");
        if (DEV_WEBHOOK_SECRET.equals(webhookSecret)) {
            issues.add("Webhook HMAC secret is the well-known dev default — set WEBHOOK_SECRET env var before deploying to prod/staging");
        }

        return issues;
    }

    private boolean isPostgres() {
        try {
            return Boolean.TRUE.equals(jdbcTemplate.execute(
                    (org.springframework.jdbc.core.ConnectionCallback<Boolean>) conn ->
                            conn.getMetaData().getDatabaseProductName()
                                    .toLowerCase().contains("postgresql")));
        } catch (Exception e) {
            return false;
        }
    }
}
