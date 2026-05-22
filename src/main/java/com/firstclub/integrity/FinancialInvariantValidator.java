package com.firstclub.integrity;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.List;

/**
 * Boot-time validator that checks DB-level financial invariants on PostgreSQL.
 *
 * <p>Runs after the full Spring context is initialized (via {@link ApplicationRunner}).
 * On non-PostgreSQL databases (H2, MySQL, etc.) the DB-level checks are skipped and
 * a warning is emitted — this allows unit tests that run against H2 to proceed.
 *
 * <h3>Invariants checked</h3>
 * <ol>
 *   <li>Ledger append-only trigger {@code trg_ledger_entries_immutable} exists.</li>
 *   <li>Ledger append-only trigger {@code trg_ledger_lines_immutable} exists.</li>
 *   <li>Single-reversal-per-entry UNIQUE index {@code uq_ledger_entries_reversal_of} exists.</li>
 *   <li>Exactly-one-success UNIQUE index {@code uq_payment_attempts_one_succeeded} exists.</li>
 *   <li>Optimistic-lock version column exists on all 7 financial mutable tables.</li>
 * </ol>
 *
 * <h3>Failure behaviour</h3>
 * <p>Any missing invariant logs a {@code CRITICAL} error and throws
 * {@link IllegalStateException}, aborting the application startup.  This prevents
 * a misconfigured node (e.g. one that missed Flyway migrations) from receiving traffic.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FinancialInvariantValidator implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;
    private final DataSource   dataSource;

    // ── Tables that must have a version column for optimistic locking ──────────

    private static final String[] VERSIONED_TABLES = {
            "payments", "invoices", "credit_notes",
            "payment_attempts", "dunning_attempts", "disputes", "refunds_v2"
    };

    // ── Required triggers ──────────────────────────────────────────────────────

    private record TriggerSpec(String table, String triggerName) {}

    private static final List<TriggerSpec> REQUIRED_TRIGGERS = List.of(
            new TriggerSpec("ledger_entries", "trg_ledger_entries_immutable"),
            new TriggerSpec("ledger_lines",   "trg_ledger_lines_immutable")
    );

    // ── Required unique indexes ────────────────────────────────────────────────

    private record IndexSpec(String table, String indexName) {}

    private static final List<IndexSpec> REQUIRED_INDEXES = List.of(
            new IndexSpec("ledger_entries",    "uq_ledger_entries_reversal_of"),
            new IndexSpec("payment_attempts",  "uq_payment_attempts_one_succeeded")
    );

    // ── ApplicationRunner ─────────────────────────────────────────────────────

    @Override
    public void run(ApplicationArguments args) {
        if (!isPostgreSQL()) {
            log.warn("[INVARIANT-VALIDATOR] Not running against PostgreSQL — skipping DB-level invariant checks. "
                    + "These checks are enforced in production environments.");
            return;
        }

        log.info("[INVARIANT-VALIDATOR] Running financial integrity invariant checks...");
        List<String> violations = new ArrayList<>();

        checkTriggers(violations);
        checkIndexes(violations);
        checkVersionColumns(violations);

        if (!violations.isEmpty()) {
            violations.forEach(v -> log.error("[INVARIANT-VALIDATOR] CRITICAL VIOLATION: {}", v));
            throw new IllegalStateException(
                    "Financial invariant check FAILED — " + violations.size() + " violation(s) detected. "
                    + "Aborting startup to prevent operating in a financially unsafe state. "
                    + "Check logs for details and ensure all Flyway migrations have been applied. "
                    + "First violation: " + violations.get(0));
        }

        log.info("[INVARIANT-VALIDATOR] All {} trigger(s), {} index(es), {} version-column(s) verified OK.",
                REQUIRED_TRIGGERS.size(), REQUIRED_INDEXES.size(), VERSIONED_TABLES.length);
    }

    // ── Checks ────────────────────────────────────────────────────────────────

    private void checkTriggers(List<String> violations) {
        for (TriggerSpec spec : REQUIRED_TRIGGERS) {
            Integer count = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM pg_trigger t
                    JOIN pg_class c ON t.tgrelid = c.oid
                    WHERE c.relname = ?
                      AND t.tgname  = ?
                      AND NOT t.tgisinternal
                    """,
                    Integer.class,
                    spec.table(), spec.triggerName());

            if (count == null || count == 0) {
                violations.add("Missing append-only trigger '" + spec.triggerName()
                        + "' on table '" + spec.table() + "'. "
                        + "Run migration V56 (or V81) to install it.");
            }
        }
    }

    private void checkIndexes(List<String> violations) {
        for (IndexSpec spec : REQUIRED_INDEXES) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pg_indexes WHERE tablename = ? AND indexname = ?",
                    Integer.class,
                    spec.table(), spec.indexName());

            if (count == null || count == 0) {
                violations.add("Missing critical unique index '" + spec.indexName()
                        + "' on table '" + spec.table() + "'. "
                        + "This index enforces a core financial invariant. Apply the relevant Flyway migration.");
            }
        }
    }

    private void checkVersionColumns(List<String> violations) {
        for (String table : VERSIONED_TABLES) {
            Integer count = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM information_schema.columns
                    WHERE table_schema = current_schema()
                      AND table_name   = ?
                      AND column_name  = 'version'
                    """,
                    Integer.class,
                    table);

            if (count == null || count == 0) {
                violations.add("Missing 'version' column on table '" + table + "'. "
                        + "Optimistic locking (JPA @Version) requires this column. Apply migration V79.");
            }
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private boolean isPostgreSQL() {
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            return meta.getDatabaseProductName().toLowerCase().contains("postgresql");
        } catch (Exception ex) {
            log.warn("[INVARIANT-VALIDATOR] Could not determine database type: {}", ex.getMessage());
            return false;
        }
    }
}
