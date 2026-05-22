package com.firstclub.platform.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks SLO breach events as Prometheus counters and gauges.
 *
 * <p>Each SLO target is read from {@code app.slo.*} properties. Breach counters are
 * incremented by domain services when they detect a violation; the counters feed into
 * Prometheus alert rules defined in {@code observability/alerts.yml}.
 *
 * <h3>Metrics emitted</h3>
 * <ul>
 *   <li>{@code slo.payment_confirm.p99_breach.total} — payment confirm P99 exceeded target</li>
 *   <li>{@code slo.payment_confirm.error_budget_consumed.total} — 5xx error counted against budget</li>
 *   <li>{@code slo.webhook_processing.p99_breach.total} — webhook P99 exceeded target</li>
 *   <li>{@code slo.dunning_recovery.failure.total} — dunning attempt ended in non-success</li>
 *   <li>{@code slo.target.payment_confirm_p99_ms} — gauge exposing the configured SLO target</li>
 *   <li>{@code slo.target.webhook_processing_p99_ms} — gauge exposing the configured SLO target</li>
 *   <li>{@code slo.target.dunning_recovery_success_rate_pct} — gauge exposing the target %</li>
 * </ul>
 */
@Component
@Slf4j
public class SloMetrics {

    static final String PAYMENT_CONFIRM_P99_BREACH       = "slo.payment_confirm.p99_breach.total";
    static final String PAYMENT_CONFIRM_ERROR_BUDGET     = "slo.payment_confirm.error_budget_consumed.total";
    static final String WEBHOOK_P99_BREACH               = "slo.webhook_processing.p99_breach.total";
    static final String DUNNING_RECOVERY_FAILURE         = "slo.dunning_recovery.failure.total";

    @Value("${app.slo.payment-confirm.target-p99-ms:3000}")
    private long paymentConfirmTargetP99Ms = 3000;

    @Value("${app.slo.payment-confirm.error-budget-pct:0.1}")
    private double paymentConfirmErrorBudgetPct = 0.1;

    @Value("${app.slo.webhook-processing.target-p99-ms:1000}")
    private long webhookTargetP99Ms = 1000;

    @Value("${app.slo.dunning-recovery.target-success-rate-pct:95}")
    private double dunningRecoveryTargetSuccessRatePct = 95.0;

    private final MeterRegistry meterRegistry;

    private Counter paymentConfirmP99BreachCounter;
    private Counter paymentConfirmErrorBudgetCounter;
    private Counter webhookP99BreachCounter;
    private Counter dunningRecoveryFailureCounter;

    // Gauges read from these atomics so the lambda captures only the AtomicLong
    private final AtomicLong paymentConfirmTargetGauge    = new AtomicLong(3000);
    private final AtomicLong webhookTargetGauge           = new AtomicLong(1000);
    private final AtomicLong dunningRecoveryTargetGauge   = new AtomicLong(95);

    public SloMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @PostConstruct
    void init() {
        paymentConfirmP99BreachCounter = Counter.builder(PAYMENT_CONFIRM_P99_BREACH)
                .description("Payment confirm P99 latency exceeded configured SLO target")
                .register(meterRegistry);

        paymentConfirmErrorBudgetCounter = Counter.builder(PAYMENT_CONFIRM_ERROR_BUDGET)
                .description("5xx error counted against the payment confirm error budget")
                .register(meterRegistry);

        webhookP99BreachCounter = Counter.builder(WEBHOOK_P99_BREACH)
                .description("Webhook processing P99 latency exceeded configured SLO target")
                .register(meterRegistry);

        dunningRecoveryFailureCounter = Counter.builder(DUNNING_RECOVERY_FAILURE)
                .description("Dunning recovery attempt ended in a non-success outcome")
                .register(meterRegistry);

        // Sync atomics with configured values (resolved after @Value injection)
        paymentConfirmTargetGauge.set(paymentConfirmTargetP99Ms);
        webhookTargetGauge.set(webhookTargetP99Ms);
        dunningRecoveryTargetGauge.set((long) dunningRecoveryTargetSuccessRatePct);

        Gauge.builder("slo.target.payment_confirm_p99_ms", paymentConfirmTargetGauge, AtomicLong::get)
                .description("Configured SLO target for payment confirm P99 (ms)")
                .register(meterRegistry);

        Gauge.builder("slo.target.webhook_processing_p99_ms", webhookTargetGauge, AtomicLong::get)
                .description("Configured SLO target for webhook processing P99 (ms)")
                .register(meterRegistry);

        Gauge.builder("slo.target.dunning_recovery_success_rate_pct", dunningRecoveryTargetGauge, AtomicLong::get)
                .description("Configured SLO target for dunning recovery success rate (%)")
                .register(meterRegistry);

        log.info("SloMetrics initialised: paymentConfirmP99={}ms, webhookP99={}ms, dunningSuccessRate={}%",
                paymentConfirmTargetP99Ms, webhookTargetP99Ms, dunningRecoveryTargetSuccessRatePct);
    }

    /**
     * Records a payment confirm P99 latency breach.
     * Call when a {@code payment.confirm} span exceeds {@code app.slo.payment-confirm.target-p99-ms}.
     */
    public void recordPaymentConfirmP99Breach(long actualMs) {
        paymentConfirmP99BreachCounter.increment();
        log.warn("SLO breach: payment.confirm P99 {}ms exceeds target {}ms",
                actualMs, paymentConfirmTargetP99Ms);
    }

    /**
     * Records a 5xx error against the payment confirm error budget.
     */
    public void recordPaymentConfirmErrorBudgetConsumed() {
        paymentConfirmErrorBudgetCounter.increment();
    }

    /**
     * Records a webhook processing P99 latency breach.
     */
    public void recordWebhookP99Breach(long actualMs) {
        webhookP99BreachCounter.increment();
        log.warn("SLO breach: webhook.ingest P99 {}ms exceeds target {}ms",
                actualMs, webhookTargetP99Ms);
    }

    /**
     * Records a dunning recovery failure (non-success outcome from the gateway retry).
     */
    public void recordDunningRecoveryFailure() {
        dunningRecoveryFailureCounter.increment();
    }

    // ── Accessors for testing ─────────────────────────────────────────────────

    public long getPaymentConfirmTargetP99Ms() {
        return paymentConfirmTargetP99Ms;
    }

    public long getWebhookTargetP99Ms() {
        return webhookTargetP99Ms;
    }

    public double getDunningRecoveryTargetSuccessRatePct() {
        return dunningRecoveryTargetSuccessRatePct;
    }
}
