package com.firstclub.dunning.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Global retry budget for the V1 dunning pipeline.
 *
 * <h3>Invariant protected</h3>
 * <p>The total number of RETRIABLE reclassified failures requeued for processing in any
 * 60-second window must not exceed {@link #BUDGET_PER_MINUTE}.  An individual attempt that
 * has already been retried {@link #MAX_RETRIES_PER_ATTEMPT} times must be dead-lettered
 * on the next cycle rather than requeued indefinitely.
 *
 * <h3>Failure mode eliminated</h3>
 * <p>Retry amplification: when the gateway returns transient failures, a naïve scheduler
 * requeues every failed attempt on the next cycle, doubling the load.  Over successive
 * cycles this becomes exponential.  The global budget cap and per-attempt cap together
 * bound the worst-case retry amplification to a predictable constant.
 *
 * <h3>Budget semantics</h3>
 * <ul>
 *   <li>The window is a 60-second rolling reset (not a fixed clock-aligned minute).</li>
 *   <li>{@link #tryConsumeRetryBudget()} atomically checks and consumes one unit; returns
 *       {@code false} if the budget is already exhausted — the caller must dead-letter
 *       the attempt instead of requeuing it.</li>
 *   <li>{@link #isPerAttemptCapExceeded(int)} is a pure predicate — it does not consume
 *       the budget; it must be evaluated separately.</li>
 * </ul>
 *
 * <h3>Observability</h3>
 * <p>The {@code dunning_retry_budget_remaining} gauge reflects the current window's
 * remaining capacity, visible in dashboards and alertable when it approaches zero.
 */
@Component
@Slf4j
public class DunningRetryBudget {

    /** Maximum retries allowed across all attempts in a 60-second window. */
    public static final int BUDGET_PER_MINUTE       = 20;

    /** Maximum number of retries for a single attempt before it is dead-lettered. */
    public static final int MAX_RETRIES_PER_ATTEMPT = 3;

    private final AtomicInteger budgetConsumed = new AtomicInteger(0);
    private final AtomicLong    remainingBudget = new AtomicLong(BUDGET_PER_MINUTE);
    private volatile long windowStartMs = System.currentTimeMillis();

    public DunningRetryBudget(MeterRegistry registry) {
        Gauge.builder("dunning_retry_budget_remaining", remainingBudget, AtomicLong::get)
             .description("Remaining retry budget in the current 60-second window")
             .register(registry);
    }

    /**
     * Attempts to consume one unit of the global retry budget.
     *
     * @return {@code true} if the budget was successfully consumed (the attempt may be
     *         requeued); {@code false} if the budget is exhausted (the attempt must be
     *         dead-lettered by the caller)
     */
    public boolean tryConsumeRetryBudget() {
        resetWindowIfExpired();
        int consumed = budgetConsumed.incrementAndGet();
        if (consumed > BUDGET_PER_MINUTE) {
            budgetConsumed.decrementAndGet(); // undo the optimistic increment
            remainingBudget.set(0);
            log.warn("[dunning-retry-budget] global budget exhausted ({}/{})",
                    BUDGET_PER_MINUTE, BUDGET_PER_MINUTE);
            return false;
        }
        remainingBudget.set(Math.max(0L, BUDGET_PER_MINUTE - consumed));
        return true;
    }

    /**
     * Returns {@code true} if the given attempt has already been retried the maximum
     * number of times and must be dead-lettered on the next cycle.
     *
     * @param retryCount the current {@code retryCount} field value from {@code DunningAttempt}
     */
    public boolean isPerAttemptCapExceeded(int retryCount) {
        return retryCount >= MAX_RETRIES_PER_ATTEMPT;
    }

    /** Returns the number of retries remaining in the current window. */
    public int getRemainingBudget() {
        resetWindowIfExpired();
        return (int) Math.max(0L, BUDGET_PER_MINUTE - budgetConsumed.get());
    }

    private void resetWindowIfExpired() {
        long now = System.currentTimeMillis();
        if (now - windowStartMs >= 60_000L) {
            synchronized (this) {
                if (now - windowStartMs >= 60_000L) {
                    int previousConsumed = budgetConsumed.getAndSet(0);
                    remainingBudget.set(BUDGET_PER_MINUTE);
                    windowStartMs = now;
                    log.debug("[dunning-retry-budget] window reset — consumed={} of {} in previous window",
                            previousConsumed, BUDGET_PER_MINUTE);
                }
            }
        }
    }
}
