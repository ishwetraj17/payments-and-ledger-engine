package com.firstclub.concurrency;

import com.firstclub.membership.PostgresIntegrationTestBase;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/**
 * Proves that PostgreSQL-specific semantics underpinning Phase 1 financial invariants
 * are functioning correctly.  These are guarantees H2 cannot provide:
 *
 * <ul>
 *   <li>Partial unique indexes block duplicate reversals and duplicate successes at DB level.</li>
 *   <li>Null values are excluded from partial index scope — non-reversal entries are unaffected.</li>
 *   <li>DECIMAL(18,4) stores sub-cent amounts without truncation.</li>
 *   <li>SELECT FOR UPDATE row-level locking serialises concurrent increments — no lost update.</li>
 * </ul>
 *
 * Dedicated lightweight test tables (psem_*) are used to avoid interfering with application
 * entity state managed by other integration tests.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("PostgreSQL Semantic Correctness — partial indexes, decimal precision, SELECT FOR UPDATE")
class PostgresSemanticIT extends PostgresIntegrationTestBase {

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager txManager;

    // ── Schema bootstrap ──────────────────────────────────────────────────────

    @BeforeAll
    void createTestSchema() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS psem_reversal_guard (
                    id             BIGINT PRIMARY KEY,
                    reversal_of_id BIGINT
                )
                """);
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS psem_uq_reversal_of
                    ON psem_reversal_guard (reversal_of_id)
                    WHERE reversal_of_id IS NOT NULL
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS psem_payment_guard (
                    id        BIGINT PRIMARY KEY,
                    intent_id BIGINT,
                    status    VARCHAR(20)
                )
                """);
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS psem_uq_one_succeeded
                    ON psem_payment_guard (intent_id)
                    WHERE status = 'SUCCEEDED'
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS psem_decimal (
                    id     BIGINT PRIMARY KEY,
                    amount DECIMAL(18,4)
                )
                """);

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS psem_sfu (
                    id      BIGINT PRIMARY KEY,
                    counter INT NOT NULL DEFAULT 0
                )
                """);
    }

    @AfterAll
    void dropTestSchema() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS psem_reversal_guard");
        jdbcTemplate.execute("DROP TABLE IF EXISTS psem_payment_guard");
        jdbcTemplate.execute("DROP TABLE IF EXISTS psem_decimal");
        jdbcTemplate.execute("DROP TABLE IF EXISTS psem_sfu");
    }

    @BeforeEach
    void truncateTables() {
        jdbcTemplate.execute("DELETE FROM psem_reversal_guard");
        jdbcTemplate.execute("DELETE FROM psem_payment_guard");
        jdbcTemplate.execute("DELETE FROM psem_decimal");
        jdbcTemplate.execute("DELETE FROM psem_sfu");
    }

    // ── Partial unique index — reversal guard ─────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("Partial unique index — second reversal of same entry rejected at DB level")
    void partialUniqueIndex_reversal_secondReversalRejected() {
        jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (1, NULL)");
        jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (2, 1)");

        assertThatThrownBy(() -> jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (3, 1)"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .as("second reversal entry pointing at same original must violate partial unique index");
    }

    @Test
    @Order(2)
    @DisplayName("Partial unique index — NULL reversal_of_id rows are never constrained")
    void partialUniqueIndex_reversal_nullsExcluded() {
        jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (1, NULL)");
        jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (2, NULL)");
        jdbcTemplate.update("INSERT INTO psem_reversal_guard VALUES (3, NULL)");

        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM psem_reversal_guard", Long.class);
        assertThat(count)
                .as("three non-reversal entries with NULL reversal_of_id must all coexist")
                .isEqualTo(3L);
    }

    // ── Partial unique index — exactly-one-succeeded guard ────────────────────

    @Test
    @Order(3)
    @DisplayName("Partial unique index — second SUCCEEDED attempt for same intent rejected at DB level")
    void partialUniqueIndex_payment_secondSucceededRejected() {
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (1, 100, 'INITIATED')");
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (2, 100, 'SUCCEEDED')");

        assertThatThrownBy(() ->
                jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (3, 100, 'SUCCEEDED')"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .as("second SUCCEEDED row for same intent must violate partial unique index");
    }

    @Test
    @Order(4)
    @DisplayName("Partial unique index — non-SUCCEEDED statuses for same intent are unrestricted")
    void partialUniqueIndex_payment_failedAndInitiatedUnrestricted() {
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (1, 200, 'INITIATED')");
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (2, 200, 'FAILED')");
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (3, 200, 'FAILED')");
        jdbcTemplate.update("INSERT INTO psem_payment_guard VALUES (4, 200, 'SUCCEEDED')");

        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM psem_payment_guard", Long.class);
        assertThat(count)
                .as("INITIATED/FAILED rows alongside one SUCCEEDED must all coexist")
                .isEqualTo(4L);
    }

    // ── DECIMAL(18,4) precision ───────────────────────────────────────────────

    @Test
    @Order(5)
    @DisplayName("DECIMAL(18,4) — sub-cent amounts stored and retrieved without truncation")
    void decimal18_4_subCentAmountsStoredExactly() {
        jdbcTemplate.update("INSERT INTO psem_decimal VALUES (1, 29.9997)");
        jdbcTemplate.update("INSERT INTO psem_decimal VALUES (2, 0.0001)");
        jdbcTemplate.update("INSERT INTO psem_decimal VALUES (3, 99999999999999.9999)");

        BigDecimal v1 = jdbcTemplate.queryForObject(
                "SELECT amount FROM psem_decimal WHERE id = 1", BigDecimal.class);
        BigDecimal v2 = jdbcTemplate.queryForObject(
                "SELECT amount FROM psem_decimal WHERE id = 2", BigDecimal.class);
        BigDecimal v3 = jdbcTemplate.queryForObject(
                "SELECT amount FROM psem_decimal WHERE id = 3", BigDecimal.class);

        assertThat(v1).isEqualByComparingTo(new BigDecimal("29.9997"));
        assertThat(v2).isEqualByComparingTo(new BigDecimal("0.0001"));
        assertThat(v3).isEqualByComparingTo(new BigDecimal("99999999999999.9999"));
    }

    // ── SELECT FOR UPDATE ─────────────────────────────────────────────────────

    @Test
    @Order(6)
    @DisplayName("SELECT FOR UPDATE — 10 concurrent increments all applied, no lost update")
    void selectForUpdate_noLostUpdateUnderConcurrency() throws Exception {
        jdbcTemplate.update("INSERT INTO psem_sfu VALUES (1, 0)");

        int threads             = 10;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneLatch  = new CountDownLatch(threads);
        AtomicInteger  errors     = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    startGate.await();
                    new TransactionTemplate(txManager).execute(status -> {
                        jdbcTemplate.queryForMap("SELECT * FROM psem_sfu WHERE id = 1 FOR UPDATE");
                        jdbcTemplate.update("UPDATE psem_sfu SET counter = counter + 1 WHERE id = 1");
                        return null;
                    });
                } catch (Exception ex) {
                    errors.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
            t.start();
        }

        startGate.countDown();
        boolean completed = doneLatch.await(30, TimeUnit.SECONDS);
        assertThat(completed).as("all threads must complete within 30 s").isTrue();
        assertThat(errors.get()).as("no thread should throw an exception").isEqualTo(0);

        Integer counter = jdbcTemplate.queryForObject(
                "SELECT counter FROM psem_sfu WHERE id = 1", Integer.class);
        assertThat(counter)
                .as("SELECT FOR UPDATE must serialise all %d increments — no lost update", threads)
                .isEqualTo(threads);
    }
}
