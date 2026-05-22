package com.firstclub.reporting.projections.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Manages DDL operations for shadow tables used in zero-downtime projection rebuilds.
 *
 * <p>All DDL is executed via {@link JdbcTemplate} rather than JPA — Hibernate's
 * session cannot manage schema changes on tables it does not own at boot time.
 *
 * <p>PostgreSQL DDL (including RENAME) is transactional, so each individual
 * statement is atomic.  The three-step rename in {@link #atomicSwap} is not a
 * single SQL transaction; if it is interrupted mid-way, the
 * {@link ProjectionRebuildCoordinator} detects the partial state via the
 * execution record status and handles recovery.
 *
 * <h3>Shadow table naming convention</h3>
 * <pre>
 *   live table:    customer_billing_summary_projection
 *   shadow table:  customer_billing_summary_projection_shadow
 * </pre>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ShadowTableManager {

    private final JdbcTemplate jdbcTemplate;

    /**
     * Maps logical projection name → actual live table name.
     * Sourced from the {@code @Table(name = ...)} annotation on each entity.
     */
    static final Map<String, String> PROJECTION_TABLE_MAP = Map.of(
            "customer_billing_summary", "customer_billing_summary_projection",
            "merchant_daily_kpi",       "merchant_daily_kpis_projection",
            "subscription_status",      "subscription_status_projection",
            "invoice_summary",          "invoice_summary_projection",
            "payment_summary",          "payment_summary_projection",
            "recon_dashboard",          "recon_dashboard_projection",
            "customer_payment_summary", "customer_payment_summary_projection",
            "ledger_balance",           "ledger_balance_projection",
            "merchant_revenue",         "merchant_revenue_projection"
    );

    /**
     * Returns the shadow table name for {@code projectionName}.
     * Convention: {@code {live_table}_shadow}.
     */
    public String shadowTableName(String projectionName) {
        return liveTableName(projectionName) + "_shadow";
    }

    /**
     * Returns the live table name for {@code projectionName}.
     * Falls back to the projection name itself when not in the map.
     */
    public String liveTableName(String projectionName) {
        return PROJECTION_TABLE_MAP.getOrDefault(projectionName, projectionName);
    }

    /**
     * Creates the shadow table as a structural clone of the live table.
     * Drops any pre-existing shadow table first (idempotent).
     *
     * <p>Uses {@code CREATE TABLE ... (LIKE ... INCLUDING ALL)} to copy column
     * definitions, defaults, constraints, and indexes.
     *
     * @param projectionName logical projection name
     */
    public void createShadow(String projectionName) {
        String live   = liveTableName(projectionName);
        String shadow = shadowTableName(projectionName);

        log.info("ShadowTableManager: dropping existing shadow {} (if any)", shadow);
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + shadow);

        log.info("ShadowTableManager: creating shadow {} from live {}", shadow, live);
        jdbcTemplate.execute("CREATE TABLE " + shadow + " (LIKE " + live + " INCLUDING ALL)");

        log.info("ShadowTableManager: shadow table {} created", shadow);
    }

    /**
     * Drops the shadow table if it exists.
     *
     * @param projectionName logical projection name
     */
    public void dropShadow(String projectionName) {
        String shadow = shadowTableName(projectionName);
        log.info("ShadowTableManager: dropping shadow table {} (if exists)", shadow);
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + shadow);
    }

    /**
     * Atomically swaps the live and shadow tables:
     * <ol>
     *   <li>{@code live → live_old} (rename existing live to backup)</li>
     *   <li>{@code shadow → live}   (rename shadow to live — reads now see fresh data)</li>
     *   <li>{@code DROP live_old}   (drop backup)</li>
     * </ol>
     *
     * <p>Each rename is a separate {@code ALTER TABLE ... RENAME} statement.
     * PostgreSQL DDL is transactional per-statement.  If step 2 fails, step 1 can
     * be undone manually by the operator (rename {@code live_old} back to {@code live}).
     * The {@link ProjectionRebuildCoordinator} marks the execution FAILED so operators
     * can identify and recover from partial swap states.
     *
     * @param projectionName logical projection name
     */
    public void atomicSwap(String projectionName) {
        String live   = liveTableName(projectionName);
        String shadow = shadowTableName(projectionName);
        String backup = live + "_old";

        log.info("ShadowTableManager: swapping {} ↔ {} (backup={})", live, shadow, backup);

        // Step 1: move current live out of the way
        jdbcTemplate.execute("ALTER TABLE " + live + " RENAME TO " + backup);

        try {
            // Step 2: promote shadow to live — reads now see fresh data
            jdbcTemplate.execute("ALTER TABLE " + shadow + " RENAME TO " + live);
        } catch (Exception e) {
            // Step 2 failed: attempt to restore the backup so the live table is intact
            log.error("ShadowTableManager: swap step 2 failed, attempting rollback of {} to {}",
                    backup, live, e);
            try {
                jdbcTemplate.execute("ALTER TABLE " + backup + " RENAME TO " + live);
                log.warn("ShadowTableManager: rollback succeeded — {} restored as {}", backup, live);
            } catch (Exception rollbackEx) {
                log.error("ShadowTableManager: CRITICAL — rollback also failed. "
                        + "Live table is missing (renamed to {}). Manual intervention required.",
                        backup, rollbackEx);
            }
            throw e;
        }

        // Step 3: drop backup
        log.info("ShadowTableManager: dropping backup table {}", backup);
        jdbcTemplate.execute("DROP TABLE " + backup);

        log.info("ShadowTableManager: swap complete — {} is now the live table", live);
    }
}
