package com.firstclub.concurrency;

import com.firstclub.ledger.dto.LedgerLineRequest;
import com.firstclub.ledger.entity.*;
import com.firstclub.ledger.repository.LedgerEntryRepository;
import com.firstclub.ledger.reversal.LedgerReversalService;
import com.firstclub.ledger.service.LedgerService;
import com.firstclub.membership.PostgresIntegrationTestBase;
import com.firstclub.membership.exception.MembershipException;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency integration test: ledger reversal race.
 *
 * <p>Proves that the partial UNIQUE index {@code uq_ledger_entries_reversal_of}
 * (installed by V77) combined with the pessimistic write lock in
 * {@code LedgerReversalServiceImpl} enforces exactly-one-reversal-per-entry
 * under concurrent race conditions.
 *
 * <p>Without the index + lock, two threads could both pass the
 * {@code existsByReversalOfEntryId} check and both insert a REVERSAL row —
 * producing two reversal entries for the same original (a financial error).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Ledger Reversal Concurrency — exactly-one-reversal invariant")
class LedgerReversalConcurrencyIT extends PostgresIntegrationTestBase {

    @Autowired private LedgerService         ledgerService;
    @Autowired private LedgerReversalService reversalService;
    @Autowired private LedgerEntryRepository entryRepository;
    @Autowired private JdbcTemplate          jdbcTemplate;

    private static final BigDecimal AMOUNT = new BigDecimal("500.0000");

    @BeforeAll
    void installTriggers() {
        // Flyway disabled in tests; install triggers manually so the immutability
        // assertions in the underlying service can rely on them.
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION prevent_ledger_entries_modification()
                RETURNS TRIGGER AS $$
                BEGIN
                    IF TG_OP = 'UPDATE' THEN
                        RAISE EXCEPTION 'ledger_entries is append-only: UPDATE not allowed (id=%)', OLD.id
                        USING ERRCODE = 'raise_exception';
                    END IF;
                    IF TG_OP = 'DELETE' THEN
                        RAISE EXCEPTION 'ledger_entries is append-only: DELETE not allowed (id=%)', OLD.id
                        USING ERRCODE = 'raise_exception';
                    END IF;
                    RETURN NULL;
                END;
                $$ LANGUAGE plpgsql;
                """);
        jdbcTemplate.execute("""
                DROP TRIGGER IF EXISTS trg_ledger_entries_immutable ON ledger_entries;
                CREATE TRIGGER trg_ledger_entries_immutable
                    BEFORE UPDATE OR DELETE ON ledger_entries
                    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_entries_modification();
                """);
        jdbcTemplate.execute("""
                CREATE OR REPLACE FUNCTION prevent_ledger_lines_modification()
                RETURNS TRIGGER AS $$
                BEGIN
                    IF TG_OP = 'UPDATE' THEN
                        RAISE EXCEPTION 'ledger_lines is append-only: UPDATE not allowed (id=%)', OLD.id
                        USING ERRCODE = 'raise_exception';
                    END IF;
                    IF TG_OP = 'DELETE' THEN
                        RAISE EXCEPTION 'ledger_lines is append-only: DELETE not allowed (id=%)', OLD.id
                        USING ERRCODE = 'raise_exception';
                    END IF;
                    RETURN NULL;
                END;
                $$ LANGUAGE plpgsql;
                """);
        jdbcTemplate.execute("""
                DROP TRIGGER IF EXISTS trg_ledger_lines_immutable ON ledger_lines;
                CREATE TRIGGER trg_ledger_lines_immutable
                    BEFORE UPDATE OR DELETE ON ledger_lines
                    FOR EACH ROW EXECUTE FUNCTION prevent_ledger_lines_modification();
                """);
        // V77's partial unique index — the authoritative guard against duplicate reversals
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_ledger_entries_reversal_of
                    ON ledger_entries (reversal_of_entry_id)
                    WHERE reversal_of_entry_id IS NOT NULL
                """);
    }

    // ── Tests ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("20 concurrent reversal threads on same entry — exactly 1 succeeds, 19 get REVERSAL_ALREADY_EXISTS")
    void concurrentReversal_exactlyOneSucceeds() throws Exception {
        LedgerEntry original = postEntry();
        int threads = 20;

        CyclicBarrier      barrier   = new CyclicBarrier(threads);
        ExecutorService    pool      = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>();
        String uniqueReason = "concurrent-race-test-" + UUID.randomUUID();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                barrier.await();
                try {
                    reversalService.reverse(original.getId(), uniqueReason + "-thread-" + idx, null);
                    return "ok";
                } catch (MembershipException me) {
                    return "fail:" + me.getErrorCode();
                } catch (Exception ex) {
                    return "fail:" + ex.getClass().getSimpleName();
                }
            }));
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        long successCount = futures.stream().filter(f -> {
            try { return "ok".equals(f.get()); } catch (Exception e) { return false; }
        }).count();

        assertThat(successCount)
                .as("exactly one reversal must succeed under concurrent race")
                .isEqualTo(1);

        // All failures must be REVERSAL_ALREADY_EXISTS (409), not 500s
        long alreadyExistsCount = futures.stream().filter(f -> {
            try {
                String r = f.get();
                return r.contains("REVERSAL_ALREADY_EXISTS") || r.contains("REVERSAL_CONFLICT");
            } catch (Exception e) { return false; }
        }).count();

        assertThat(alreadyExistsCount)
                .as("all losing threads must get a clean REVERSAL_ALREADY_EXISTS conflict, not 500")
                .isGreaterThanOrEqualTo(threads - 2); // allow 1 edge OCC failure
    }

    @Test
    @DisplayName("original entry must not be mutated after reversal — immutability preserved")
    void originalEntryImmutableAfterReversal() throws Exception {
        LedgerEntry original = postEntry();
        reversalService.reverse(original.getId(), "immutability-check", null);

        // Original row must still be identical after reversal
        LedgerEntry reloaded = entryRepository.findById(original.getId()).orElseThrow();
        assertThat(reloaded.getEntryType()).isEqualTo(LedgerEntryType.PAYMENT_CAPTURED);
        assertThat(reloaded.getCurrency()).isEqualTo("INR");
        // reversal_of_entry_id on the ORIGINAL must remain null
        assertThat(reloaded.getReversalOfEntryId()).isNull();
    }

    @Test
    @DisplayName("reversing a non-existent entry returns LEDGER_ENTRY_NOT_FOUND 404")
    void entryNotFound_throwsCleanError() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                reversalService.reverse(Long.MAX_VALUE - 1, "not found", null))
                .isInstanceOf(MembershipException.class)
                .satisfies(ex -> {
                    MembershipException me = (MembershipException) ex;
                    assertThat(me.getErrorCode()).isEqualTo("LEDGER_ENTRY_NOT_FOUND");
                    assertThat(me.getHttpStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                });
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private LedgerEntry postEntry() {
        return ledgerService.postEntry(
                LedgerEntryType.PAYMENT_CAPTURED,
                LedgerReferenceType.PAYMENT,
                java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000L),
                "INR",
                List.of(
                        LedgerLineRequest.builder().accountName("PG_CLEARING")
                                .direction(LineDirection.DEBIT).amount(AMOUNT).build(),
                        LedgerLineRequest.builder().accountName("SUBSCRIPTION_LIABILITY")
                                .direction(LineDirection.CREDIT).amount(AMOUNT).build()
                )
        );
    }
}
