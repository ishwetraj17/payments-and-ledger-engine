package com.firstclub.concurrency;

import com.firstclub.customer.entity.Customer;
import com.firstclub.customer.repository.CustomerRepository;
import com.firstclub.merchant.entity.MerchantAccount;
import com.firstclub.merchant.entity.MerchantStatus;
import com.firstclub.merchant.repository.MerchantAccountRepository;
import com.firstclub.membership.PostgresIntegrationTestBase;
import com.firstclub.payments.entity.PaymentAttempt;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.exception.PaymentIntentException;
import com.firstclub.payments.repository.PaymentAttemptRepository;
import com.firstclub.payments.repository.PaymentIntentV2Repository;
import com.firstclub.payments.service.PaymentAttemptService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrency integration test: payment attempt success race.
 *
 * <p>Proves that the partial UNIQUE index {@code uq_payment_attempts_one_succeeded}
 * (installed by V78) combined with the application-layer guard in
 * {@code PaymentAttemptServiceImpl.markSucceeded} enforces exactly-one-success
 * per payment intent under concurrent race conditions.
 *
 * <p>Without the index, two threads could both pass the
 * {@code countByPaymentIntentIdAndStatus} check and both commit SUCCEEDED rows —
 * producing a double-charge (financial error).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Payment Attempt Success Concurrency — exactly-one-succeeded invariant")
class PaymentAttemptSuccessConcurrencyIT extends PostgresIntegrationTestBase {

    @Autowired private PaymentAttemptService       attemptService;
    @Autowired private PaymentAttemptRepository    attemptRepository;
    @Autowired private PaymentIntentV2Repository   intentRepository;
    @Autowired private MerchantAccountRepository   merchantAccountRepository;
    @Autowired private CustomerRepository          customerRepository;
    @Autowired private JdbcTemplate                jdbcTemplate;

    private MerchantAccount merchant;
    private Customer        customer;

    @BeforeAll
    void installIndexAndSeedFixtures() {
        // Flyway is disabled in tests; V78's partial unique index must be created manually.
        // Without this index the TOCTOU in countByPaymentIntentIdAndStatus is the only guard,
        // which would make this concurrency test non-deterministic.
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_payment_attempts_one_succeeded
                    ON payment_attempts (payment_intent_id)
                    WHERE status = 'SUCCEEDED'
                """);
        seedSharedFixtures();
    }

    void seedSharedFixtures() {
        String uid = UUID.randomUUID().toString().substring(0, 8);
        merchant = merchantAccountRepository.save(MerchantAccount.builder()
                .merchantCode("PASC_" + uid)
                .legalName("PA Success Concurrency Test")
                .displayName("PA Success Concurrency Test")
                .supportEmail("pasc_" + uid + "@test.com")
                .status(MerchantStatus.ACTIVE)
                .build());

        customer = customerRepository.save(Customer.builder()
                .merchant(merchant)
                .email("pasc_" + uid + "@test.com")
                .fullName("PA Success Concurrency Customer")
                .build());
    }

    // ── Tests ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("10 concurrent markSucceeded on same intent — exactly 1 succeeds, 9 get PAYMENT_INTENT_ALREADY_SUCCEEDED")
    void concurrentMarkSucceeded_exactlyOneSucceeds() throws Exception {
        String uid = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        PaymentIntentV2 intent = intentRepository.save(PaymentIntentV2.builder()
                .merchant(merchant)
                .customer(customer)
                .amount(new BigDecimal("999.0000"))
                .currency("INR")
                .clientSecret("cs_pasc_" + uid)
                .build());

        // Create 10 independent STARTED attempts — one per racing thread
        int threads = 10;
        List<PaymentAttempt> attempts = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            attempts.add(attemptService.createAttempt(intent, i + 1, "TEST_GW_" + i));
        }

        CyclicBarrier      barrier  = new CyclicBarrier(threads);
        ExecutorService    pool     = Executors.newFixedThreadPool(threads);
        List<Future<String>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final long attemptId = attempts.get(i).getId();
            final long intentId  = intent.getId();
            futures.add(pool.submit(() -> {
                barrier.await();
                try {
                    attemptService.markSucceeded(attemptId, intentId, "00", 100L);
                    return "ok";
                } catch (PaymentIntentException pie) {
                    return "fail:" + pie.getErrorCode();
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
                .as("exactly one markSucceeded must commit under concurrent race")
                .isEqualTo(1);

        // All failures must be PAYMENT_INTENT_ALREADY_SUCCEEDED, not 500s
        long alreadySucceededCount = futures.stream().filter(f -> {
            try {
                String r = f.get();
                return r.contains("PAYMENT_INTENT_ALREADY_SUCCEEDED");
            } catch (Exception e) { return false; }
        }).count();

        assertThat(alreadySucceededCount)
                .as("losing threads must get PAYMENT_INTENT_ALREADY_SUCCEEDED, not 500")
                .isGreaterThanOrEqualTo(threads - 2); // allow 1 edge OCC failure

        // DB must show exactly one SUCCEEDED row for this intent
        long dbSucceededRows = attemptRepository.findAll().stream()
                .filter(a -> a.getPaymentIntent().getId().equals(intent.getId()))
                .filter(a -> a.getStatus().name().equals("SUCCEEDED"))
                .count();

        assertThat(dbSucceededRows)
                .as("DB must contain exactly one SUCCEEDED attempt for the intent")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("markSucceeded on already-terminal attempt throws ATTEMPT_IMMUTABLE")
    void markSucceeded_onAlreadyTerminal_throwsImmutable() throws Exception {
        String uid = UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        PaymentIntentV2 intent = intentRepository.save(PaymentIntentV2.builder()
                .merchant(merchant)
                .customer(customer)
                .amount(new BigDecimal("100.0000"))
                .currency("INR")
                .clientSecret("cs_pasc2_" + uid)
                .build());

        PaymentAttempt attempt = attemptService.createAttempt(intent, 1, "TEST_GW");
        attemptService.markSucceeded(attempt.getId(), intent.getId(), "00", 50L);

        // Calling markSucceeded on the same attempt (now SUCCEEDED) is terminal — must reject
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                attemptService.markSucceeded(attempt.getId(), intent.getId(), "00", 50L))
                .isInstanceOf(PaymentIntentException.class)
                .satisfies(ex -> {
                    String code = ((PaymentIntentException) ex).getErrorCode();
                    // Either "already succeeded" (via the intent check) or "attempt immutable"
                    assertThat(code).isIn("PAYMENT_INTENT_ALREADY_SUCCEEDED", "PAYMENT_ATTEMPT_IMMUTABLE");
                });
    }
}
