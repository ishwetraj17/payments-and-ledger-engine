package com.firstclub.dunning.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P5 — Retry Governance: {@link DunningRetryBudget} unit tests.
 *
 * <h3>Invariant verified</h3>
 * <p>The retry budget must bound total retries to {@link DunningRetryBudget#BUDGET_PER_MINUTE}
 * per 60-second window and must refuse further retries for any individual attempt that has
 * already been retried {@link DunningRetryBudget#MAX_RETRIES_PER_ATTEMPT} times.  Callers
 * that receive {@code false} from either check must dead-letter the attempt (transition to
 * TERMINAL_DECLINED) rather than requeuing it.
 */
@DisplayName("P5 — DunningRetryBudget retry governance")
class DunningP5RetryBudgetTest {

    private SimpleMeterRegistry meterRegistry;
    private DunningRetryBudget  retryBudget;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        retryBudget   = new DunningRetryBudget(meterRegistry);
    }

    // ── Global budget consumption ─────────────────────────────────────────────

    @Nested
    @DisplayName("Global budget")
    class GlobalBudget {

        @Test
        @DisplayName("fresh budget: first consume returns true")
        void freshBudget_firstConsumeReturnsTrue() {
            assertThat(retryBudget.tryConsumeRetryBudget()).isTrue();
        }

        @Test
        @DisplayName("budget drains exactly BUDGET_PER_MINUTE times before exhaustion")
        void budgetExhaustesAfterLimit() {
            int limit = DunningRetryBudget.BUDGET_PER_MINUTE;
            for (int i = 0; i < limit; i++) {
                assertThat(retryBudget.tryConsumeRetryBudget())
                        .as("consume #%d should succeed", i + 1).isTrue();
            }
            // Next consume must fail — budget exhausted
            assertThat(retryBudget.tryConsumeRetryBudget()).isFalse();
        }

        @Test
        @DisplayName("getRemainingBudget starts at BUDGET_PER_MINUTE")
        void initialRemaining_equalsLimit() {
            assertThat(retryBudget.getRemainingBudget()).isEqualTo(DunningRetryBudget.BUDGET_PER_MINUTE);
        }

        @Test
        @DisplayName("getRemainingBudget decrements with each successful consume")
        void remainingDecrementsOnConsume() {
            retryBudget.tryConsumeRetryBudget();
            retryBudget.tryConsumeRetryBudget();
            retryBudget.tryConsumeRetryBudget();
            assertThat(retryBudget.getRemainingBudget())
                    .isEqualTo(DunningRetryBudget.BUDGET_PER_MINUTE - 3);
        }

        @Test
        @DisplayName("getRemainingBudget does not go below zero after exhaustion")
        void remainingNeverNegative() {
            int limit = DunningRetryBudget.BUDGET_PER_MINUTE;
            for (int i = 0; i < limit + 5; i++) retryBudget.tryConsumeRetryBudget();
            assertThat(retryBudget.getRemainingBudget()).isEqualTo(0);
        }

        @Test
        @DisplayName("dunning_retry_budget_remaining gauge starts at BUDGET_PER_MINUTE")
        void gauge_initialValue() {
            double gaugeValue = meterRegistry
                    .find("dunning_retry_budget_remaining")
                    .gauge()
                    .value();
            assertThat(gaugeValue).isEqualTo(DunningRetryBudget.BUDGET_PER_MINUTE);
        }

        @Test
        @DisplayName("dunning_retry_budget_remaining gauge decrements after consume")
        void gauge_decrementsAfterConsume() {
            retryBudget.tryConsumeRetryBudget();
            double gaugeValue = meterRegistry
                    .find("dunning_retry_budget_remaining")
                    .gauge()
                    .value();
            assertThat(gaugeValue).isEqualTo(DunningRetryBudget.BUDGET_PER_MINUTE - 1);
        }
    }

    // ── Per-attempt cap ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Per-attempt cap")
    class PerAttemptCap {

        @Test
        @DisplayName("retryCount < MAX_RETRIES_PER_ATTEMPT → not exceeded")
        void belowCap_notExceeded() {
            int cap = DunningRetryBudget.MAX_RETRIES_PER_ATTEMPT;
            assertThat(retryBudget.isPerAttemptCapExceeded(cap - 1)).isFalse();
        }

        @Test
        @DisplayName("retryCount == MAX_RETRIES_PER_ATTEMPT → exceeded")
        void atCap_exceeded() {
            assertThat(retryBudget.isPerAttemptCapExceeded(DunningRetryBudget.MAX_RETRIES_PER_ATTEMPT))
                    .isTrue();
        }

        @Test
        @DisplayName("retryCount > MAX_RETRIES_PER_ATTEMPT → exceeded")
        void aboveCap_exceeded() {
            assertThat(retryBudget.isPerAttemptCapExceeded(DunningRetryBudget.MAX_RETRIES_PER_ATTEMPT + 1))
                    .isTrue();
        }

        @Test
        @DisplayName("retryCount=0 → not exceeded (first attempt)")
        void zero_notExceeded() {
            assertThat(retryBudget.isPerAttemptCapExceeded(0)).isFalse();
        }

        @Test
        @DisplayName("isPerAttemptCapExceeded does not consume global budget")
        void capCheck_doesNotConsumeBudget() {
            int before = retryBudget.getRemainingBudget();
            retryBudget.isPerAttemptCapExceeded(5);
            assertThat(retryBudget.getRemainingBudget()).isEqualTo(before);
        }
    }

    // ── Dead-letter semantics ─────────────────────────────────────────────────

    @Nested
    @DisplayName("Dead-letter guard: budget exhausted + per-attempt cap")
    class DeadLetterGuard {

        @Test
        @DisplayName("exhausted global budget → tryConsume returns false; dead-letter required")
        void exhaustedGlobalBudget_mustDeadLetter() {
            int limit = DunningRetryBudget.BUDGET_PER_MINUTE;
            for (int i = 0; i < limit; i++) retryBudget.tryConsumeRetryBudget();

            boolean canRetry = retryBudget.tryConsumeRetryBudget();
            assertThat(canRetry).isFalse();
        }

        @Test
        @DisplayName("per-attempt cap reached → dead-letter; global budget unaffected")
        void perAttemptCapReached_deadLetter_budgetUnchanged() {
            int remainingBefore = retryBudget.getRemainingBudget();

            boolean capExceeded = retryBudget.isPerAttemptCapExceeded(DunningRetryBudget.MAX_RETRIES_PER_ATTEMPT);
            assertThat(capExceeded).isTrue();
            assertThat(retryBudget.getRemainingBudget()).isEqualTo(remainingBefore);
        }
    }
}
