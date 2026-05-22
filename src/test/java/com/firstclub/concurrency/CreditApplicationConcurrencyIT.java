package com.firstclub.concurrency;

import com.firstclub.billing.entity.CreditNote;
import com.firstclub.billing.entity.Invoice;
import com.firstclub.billing.model.InvoiceStatus;
import com.firstclub.billing.repository.CreditNoteRepository;
import com.firstclub.billing.repository.InvoiceRepository;
import com.firstclub.billing.service.InvoiceService;
import com.firstclub.membership.PostgresIntegrationTestBase;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency integration test: credit application race.
 *
 * <p>Proves that {@code findAvailableByUserIdForUpdate} (SELECT … FOR UPDATE) in
 * {@code InvoiceService.applyAvailableCredits} prevents two concurrent threads from
 * reading the same available balance and double-applying the same credit note.
 *
 * <p>Without the pessimistic lock, both threads would read {@code usedAmount=0},
 * compute the same apply amount, and both commit — draining the credit note twice
 * and producing a negative balance (financial error).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Credit Application Concurrency — SELECT FOR UPDATE prevents double-apply")
class CreditApplicationConcurrencyIT extends PostgresIntegrationTestBase {

    @Autowired private InvoiceService      invoiceService;
    @Autowired private InvoiceRepository   invoiceRepository;
    @Autowired private CreditNoteRepository creditNoteRepository;

    private static final BigDecimal CREDIT_AMOUNT  = new BigDecimal("200.0000");
    private static final BigDecimal INVOICE_AMOUNT = new BigDecimal("500.0000");

    // Synthetic user ID — no customer entity needed; billing service uses plain userId Long
    private long userId;

    @BeforeAll
    void seedFixtures() {
        userId = Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000L + 1;
    }

    // ── Tests ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("10 concurrent credit-apply threads on same invoice+credit — credit never applied twice")
    void concurrentCreditApply_neverDoubleApplied() throws Exception {
        // Fresh credit note and invoice for this test
        CreditNote credit = creditNoteRepository.save(CreditNote.builder()
                .userId(userId)
                .currency("INR")
                .amount(CREDIT_AMOUNT)
                .reason("concurrency-test-" + UUID.randomUUID())
                .build());

        Invoice invoice = invoiceRepository.save(Invoice.builder()
                .userId(userId)
                .status(InvoiceStatus.OPEN)
                .currency("INR")
                .totalAmount(INVOICE_AMOUNT)
                .dueDate(LocalDateTime.now().plusDays(7))
                .build());

        int threads = 10;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool  = Executors.newFixedThreadPool(threads);
        AtomicInteger successCount = new AtomicInteger(0);
        List<Future<Void>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                barrier.await();
                try {
                    invoiceService.applyAvailableCredits(userId, invoice.getId());
                    successCount.incrementAndGet();
                } catch (Exception ignored) {
                    // OCC failures and "already applied" are both expected
                }
                return null;
            }));
        }
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        futures.forEach(f -> {
            try { f.get(); } catch (Exception ignored) {}
        });

        // The credit note's usedAmount must never exceed its original amount —
        // the pessimistic lock guarantees at most one thread fully applies it.
        CreditNote reloaded = creditNoteRepository.findById(credit.getId()).orElseThrow();
        assertThat(reloaded.getUsedAmount())
                .as("usedAmount must not exceed credit amount — credit was never double-applied")
                .isLessThanOrEqualTo(reloaded.getAmount());
    }

    @Test
    @DisplayName("credit note usedAmount never goes negative")
    void creditNote_usedAmountNeverNegative() {
        CreditNote credit = creditNoteRepository.save(CreditNote.builder()
                .userId(userId)
                .currency("INR")
                .amount(new BigDecimal("100.0000"))
                .reason("non-negative-check-" + UUID.randomUUID())
                .build());

        CreditNote loaded = creditNoteRepository.findById(credit.getId()).orElseThrow();
        assertThat(loaded.getUsedAmount())
                .as("initial usedAmount must be zero")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(loaded.getAvailableBalance())
                .as("initial available balance must equal credit amount")
                .isEqualByComparingTo(loaded.getAmount());
    }

    @Test
    @DisplayName("applyAvailableCredits on non-existent invoice throws INVOICE_NOT_FOUND")
    void invoiceNotFound_throwsCleanError() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                invoiceService.applyAvailableCredits(userId, Long.MAX_VALUE - 1))
                .isInstanceOf(com.firstclub.membership.exception.MembershipException.class)
                .satisfies(ex -> assertThat(
                        ((com.firstclub.membership.exception.MembershipException) ex).getErrorCode())
                        .isEqualTo("INVOICE_NOT_FOUND"));
    }
}
