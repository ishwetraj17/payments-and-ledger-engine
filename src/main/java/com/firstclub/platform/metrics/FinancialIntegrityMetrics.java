package com.firstclub.platform.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.Getter;
import org.springframework.stereotype.Component;

/**
 * Micrometer counters for Phase 1 financial integrity events.
 *
 * <p>Complements {@link FinancialMetrics} with counters that specifically track
 * safety-net activations — events that should be rare in a healthy system and whose
 * elevation signals a bug, misconfiguration, or attack requiring investigation.
 *
 * <h3>Metric names</h3>
 * <pre>
 *   integrity.idempotency.conflict.total       — duplicate request blocked by idempotency key
 *   integrity.optimistic.lock.failure.total    — OCC version mismatch on financial entity update
 *   integrity.reversal.conflict.total          — attempt to reverse an already-reversed ledger entry
 *   integrity.dunning.recovery.total           — stale/crashed dunning attempt reset by recovery job
 *   integrity.recon.mismatch.total             — reconciliation found an invoice/payment discrepancy
 *   integrity.recon.missing.ledger.entry.total — captured payment has no PAYMENT_CAPTURED ledger entry
 *   integrity.recon.stale.dunning.total        — DunningExecutionLog stuck in INITIATED > 30 min
 * </pre>
 *
 * <h3>Usage pattern</h3>
 * <pre>{@code
 * // In a Spring-managed bean:
 * @Autowired FinancialIntegrityMetrics integrityMetrics;
 *
 * // On conflict detection:
 * integrityMetrics.getReversalConflict().increment();
 * }</pre>
 */
@Component
@Getter
public class FinancialIntegrityMetrics {

    /** Duplicate request blocked by an idempotency key check. */
    private final Counter idempotencyConflict;

    /**
     * Optimistic-lock version mismatch on a financial entity (@Version column check failed).
     * Typically retried by the caller; elevation indicates lock contention spike.
     */
    private final Counter optimisticLockFailure;

    /** Attempt to reverse a ledger entry that already has a REVERSAL child row. */
    private final Counter reversalConflict;

    /**
     * Stale or crashed dunning attempt reset to SCHEDULED by the recovery job.
     * Indicates a prior execution died without reaching a terminal state.
     */
    private final Counter dunningRecovery;

    /**
     * Invoice/payment amount or linkage discrepancy found during nightly reconciliation.
     * Covers INVOICE_NO_PAYMENT, PAYMENT_NO_INVOICE, AMOUNT_MISMATCH, and DUPLICATE_GATEWAY_TXN.
     */
    private final Counter reconMismatch;

    /**
     * Captured payment with no corresponding PAYMENT_CAPTURED ledger entry.
     * Indicates double-entry bookkeeping is incomplete for this payment.
     */
    private final Counter reconMissingLedgerEntry;

    /**
     * DunningExecutionLog stuck in INITIATED for more than the stale threshold (30 min).
     * Gateway charge outcome is unknown; requires manual investigation.
     */
    private final Counter reconStaleDunning;

    public FinancialIntegrityMetrics(MeterRegistry registry) {
        this.idempotencyConflict = Counter.builder("integrity.idempotency.conflict.total")
                .description("Duplicate requests blocked by idempotency key enforcement")
                .register(registry);

        this.optimisticLockFailure = Counter.builder("integrity.optimistic.lock.failure.total")
                .description("Optimistic-lock version mismatches on financial entity updates (@Version)")
                .register(registry);

        this.reversalConflict = Counter.builder("integrity.reversal.conflict.total")
                .description("Attempts to reverse a ledger entry that already has a reversal child")
                .register(registry);

        this.dunningRecovery = Counter.builder("integrity.dunning.recovery.total")
                .description("Stale or crashed dunning attempts reset to SCHEDULED by the recovery job")
                .register(registry);

        this.reconMismatch = Counter.builder("integrity.recon.mismatch.total")
                .description("Invoice/payment discrepancies found during nightly reconciliation")
                .register(registry);

        this.reconMissingLedgerEntry = Counter.builder("integrity.recon.missing.ledger.entry.total")
                .description("Captured payments with no PAYMENT_CAPTURED ledger entry (incomplete double-entry)")
                .register(registry);

        this.reconStaleDunning = Counter.builder("integrity.recon.stale.dunning.total")
                .description("DunningExecutionLog entries stuck in INITIATED beyond the stale threshold")
                .register(registry);
    }
}
