package com.firstclub.platform.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;

/**
 * Named observations for the payment platform.
 *
 * <p>Each constant defines a span name aligned with the distributed-tracing specification.
 * With {@code micrometer-tracing-bridge-otel} on the classpath, every
 * {@link Observation} is automatically converted into an OpenTelemetry {@link io.opentelemetry.api.trace.Span}.
 *
 * <h3>Usage in a service method</h3>
 * <pre>{@code
 *   Observation obs = paymentObservations.paymentConfirm(intentId, merchantId);
 *   obs.observe(() -> {
 *       // business logic
 *   });
 * }</pre>
 *
 * <h3>Span names</h3>
 * The constants match the spans specified in the Phase A tracing contract:
 * {@code payment.confirm}, {@code risk.evaluate}, {@code idempotency.check},
 * {@code webhook.ingest}, {@code dunning.phase_a}, {@code dunning.phase_b},
 * {@code dunning.phase_c}, {@code outbox.dispatch}.
 */
@RequiredArgsConstructor
public class PaymentObservations {

    // ── Span name constants ────────────────────────────────────────────────────

    public static final String SPAN_PAYMENT_CONFIRM     = "payment.confirm";
    public static final String SPAN_RISK_EVALUATE       = "risk.evaluate";
    public static final String SPAN_IDEMPOTENCY_CHECK   = "idempotency.check";
    public static final String SPAN_WEBHOOK_INGEST      = "webhook.ingest";
    public static final String SPAN_DUNNING_PHASE_A     = "dunning.phase_a";
    public static final String SPAN_DUNNING_PHASE_B     = "dunning.phase_b";
    public static final String SPAN_DUNNING_PHASE_C     = "dunning.phase_c";
    public static final String SPAN_OUTBOX_DISPATCH     = "outbox.dispatch";
    public static final String SPAN_GATEWAY_CALL        = "gateway.call";
    public static final String SPAN_RECON_RESOLVE       = "recon.resolve";

    // ── Attribute key constants ────────────────────────────────────────────────

    public static final String ATTR_MERCHANT_ID         = "payment.merchant_id";
    public static final String ATTR_PAYMENT_INTENT_ID   = "payment.intent_id";
    public static final String ATTR_ATTEMPT_ID          = "payment.attempt_id";
    public static final String ATTR_GATEWAY             = "payment.gateway";
    public static final String ATTR_WEBHOOK_EVENT_ID    = "webhook.event_id";
    public static final String ATTR_EVENT_TYPE          = "outbox.event_type";
    public static final String ATTR_DUNNING_ATTEMPT_ID  = "dunning.attempt_id";
    public static final String ATTR_RISK_ACTION         = "risk.action";

    private final ObservationRegistry registry;

    // ── Factory methods ────────────────────────────────────────────────────────

    /**
     * Creates a named observation for a payment confirm operation.
     * Caller is responsible for calling {@code observe()} or starting/stopping it manually.
     */
    public Observation paymentConfirm(Long intentId, Long merchantId) {
        return Observation.createNotStarted(SPAN_PAYMENT_CONFIRM, registry)
                .lowCardinalityKeyValue(ATTR_MERCHANT_ID, String.valueOf(merchantId))
                .highCardinalityKeyValue(ATTR_PAYMENT_INTENT_ID, String.valueOf(intentId));
    }

    /** Creates a named observation for a risk evaluation. */
    public Observation riskEvaluate(Long intentId, Long merchantId) {
        return Observation.createNotStarted(SPAN_RISK_EVALUATE, registry)
                .lowCardinalityKeyValue(ATTR_MERCHANT_ID, String.valueOf(merchantId))
                .highCardinalityKeyValue(ATTR_PAYMENT_INTENT_ID, String.valueOf(intentId));
    }

    /** Creates a named observation for an idempotency key check. */
    public Observation idempotencyCheck(String key) {
        return Observation.createNotStarted(SPAN_IDEMPOTENCY_CHECK, registry)
                .highCardinalityKeyValue("idempotency.key", key);
    }

    /** Creates a named observation for webhook ingestion. */
    public Observation webhookIngest(String eventId, String provider) {
        return Observation.createNotStarted(SPAN_WEBHOOK_INGEST, registry)
                .highCardinalityKeyValue(ATTR_WEBHOOK_EVENT_ID, eventId)
                .lowCardinalityKeyValue("webhook.provider", provider);
    }

    /** Creates a named observation for a gateway call. */
    public Observation gatewayCall(String gateway, Long intentId) {
        return Observation.createNotStarted(SPAN_GATEWAY_CALL, registry)
                .lowCardinalityKeyValue(ATTR_GATEWAY, gateway)
                .highCardinalityKeyValue(ATTR_PAYMENT_INTENT_ID, String.valueOf(intentId));
    }

    /** Creates a named observation for outbox event dispatch. */
    public Observation outboxDispatch(String eventType) {
        return Observation.createNotStarted(SPAN_OUTBOX_DISPATCH + "." + eventType, registry)
                .lowCardinalityKeyValue(ATTR_EVENT_TYPE, eventType);
    }

    /** Creates a named observation for dunning phase A. */
    public Observation dunningPhaseA(Long attemptId) {
        return Observation.createNotStarted(SPAN_DUNNING_PHASE_A, registry)
                .highCardinalityKeyValue(ATTR_DUNNING_ATTEMPT_ID, String.valueOf(attemptId));
    }

    /** Creates a named observation for dunning phase B. */
    public Observation dunningPhaseB(Long attemptId) {
        return Observation.createNotStarted(SPAN_DUNNING_PHASE_B, registry)
                .highCardinalityKeyValue(ATTR_DUNNING_ATTEMPT_ID, String.valueOf(attemptId));
    }

    /** Creates a named observation for dunning phase C (reconciliation). */
    public Observation dunningPhaseC(Long attemptId) {
        return Observation.createNotStarted(SPAN_DUNNING_PHASE_C, registry)
                .highCardinalityKeyValue(ATTR_DUNNING_ATTEMPT_ID, String.valueOf(attemptId));
    }

    /** Creates a named observation for UNKNOWN outcome reconciliation. */
    public Observation reconResolve(Long intentId) {
        return Observation.createNotStarted(SPAN_RECON_RESOLVE, registry)
                .highCardinalityKeyValue(ATTR_PAYMENT_INTENT_ID, String.valueOf(intentId));
    }
}
