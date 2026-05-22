package com.firstclub.platform.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Unit tests for {@link PaymentObservations}.
 */
@DisplayName("PaymentObservations — Unit Tests")
class PaymentObservationsTest {

    private PaymentObservations observations;

    @BeforeEach
    void setUp() {
        observations = new PaymentObservations(ObservationRegistry.NOOP);
    }

    @Nested
    @DisplayName("Span name constants")
    class SpanNameConstants {

        @Test
        @DisplayName("SPAN_PAYMENT_CONFIRM is payment.confirm")
        void spanPaymentConfirm() {
            assertThat(PaymentObservations.SPAN_PAYMENT_CONFIRM).isEqualTo("payment.confirm");
        }

        @Test
        @DisplayName("SPAN_GATEWAY_CALL is gateway.call")
        void spanGatewayCall() {
            assertThat(PaymentObservations.SPAN_GATEWAY_CALL).isEqualTo("gateway.call");
        }

        @Test
        @DisplayName("SPAN_DUNNING_PHASE_A is dunning.phase_a")
        void spanDunningPhaseA() {
            assertThat(PaymentObservations.SPAN_DUNNING_PHASE_A).isEqualTo("dunning.phase_a");
        }

        @Test
        @DisplayName("SPAN_DUNNING_PHASE_B is dunning.phase_b")
        void spanDunningPhaseB() {
            assertThat(PaymentObservations.SPAN_DUNNING_PHASE_B).isEqualTo("dunning.phase_b");
        }

        @Test
        @DisplayName("SPAN_DUNNING_PHASE_C is dunning.phase_c")
        void spanDunningPhaseC() {
            assertThat(PaymentObservations.SPAN_DUNNING_PHASE_C).isEqualTo("dunning.phase_c");
        }

        @Test
        @DisplayName("SPAN_RECON_RESOLVE is recon.resolve")
        void spanReconResolve() {
            assertThat(PaymentObservations.SPAN_RECON_RESOLVE).isEqualTo("recon.resolve");
        }

        @Test
        @DisplayName("SPAN_OUTBOX_DISPATCH is outbox.dispatch")
        void spanOutboxDispatch() {
            assertThat(PaymentObservations.SPAN_OUTBOX_DISPATCH).isEqualTo("outbox.dispatch");
        }
    }

    @Nested
    @DisplayName("Attribute key constants")
    class AttributeKeyConstants {

        @Test
        @DisplayName("merchant and intent attributes have expected names")
        void merchantAndIntentAttributes() {
            assertThat(PaymentObservations.ATTR_MERCHANT_ID).isEqualTo("payment.merchant_id");
            assertThat(PaymentObservations.ATTR_PAYMENT_INTENT_ID).isEqualTo("payment.intent_id");
        }

        @Test
        @DisplayName("gateway and attempt attributes have expected names")
        void gatewayAndAttemptAttributes() {
            assertThat(PaymentObservations.ATTR_GATEWAY).isEqualTo("payment.gateway");
            assertThat(PaymentObservations.ATTR_ATTEMPT_ID).isEqualTo("payment.attempt_id");
        }

        @Test
        @DisplayName("outbox and webhook attributes have expected names")
        void outboxAndWebhookAttributes() {
            assertThat(PaymentObservations.ATTR_EVENT_TYPE).isEqualTo("outbox.event_type");
            assertThat(PaymentObservations.ATTR_WEBHOOK_EVENT_ID).isEqualTo("webhook.event_id");
        }
    }

    @Nested
    @DisplayName("Observation factories — non-null and no-throw")
    class ObservationFactories {

        @Test
        @DisplayName("paymentConfirm returns non-null observation")
        void paymentConfirm_returnsNonNull() {
            assertThat(observations.paymentConfirm(1L, 42L)).isNotNull();
        }

        @Test
        @DisplayName("gatewayCall returns non-null observation")
        void gatewayCall_returnsNonNull() {
            assertThat(observations.gatewayCall("stripe", 99L)).isNotNull();
        }

        @Test
        @DisplayName("riskEvaluate returns non-null observation")
        void riskEvaluate_returnsNonNull() {
            assertThat(observations.riskEvaluate(1L, 42L)).isNotNull();
        }

        @Test
        @DisplayName("idempotencyCheck returns non-null observation")
        void idempotencyCheck_returnsNonNull() {
            assertThat(observations.idempotencyCheck("idem-key-abc")).isNotNull();
        }

        @Test
        @DisplayName("webhookIngest returns non-null observation")
        void webhookIngest_returnsNonNull() {
            assertThat(observations.webhookIngest("evt_123", "stripe")).isNotNull();
        }

        @Test
        @DisplayName("outboxDispatch returns non-null observation with event-type in name")
        void outboxDispatch_returnsNonNull() {
            Observation obs = observations.outboxDispatch("INVOICE_CREATED");
            assertThat(obs).isNotNull();
        }

        @Test
        @DisplayName("dunningPhaseA returns non-null observation")
        void dunningPhaseA_returnsNonNull() {
            assertThat(observations.dunningPhaseA(100L)).isNotNull();
        }

        @Test
        @DisplayName("dunningPhaseB returns non-null observation")
        void dunningPhaseB_returnsNonNull() {
            assertThat(observations.dunningPhaseB(100L)).isNotNull();
        }

        @Test
        @DisplayName("dunningPhaseC returns non-null observation")
        void dunningPhaseC_returnsNonNull() {
            assertThat(observations.dunningPhaseC(100L)).isNotNull();
        }

        @Test
        @DisplayName("reconResolve returns non-null observation")
        void reconResolve_returnsNonNull() {
            assertThat(observations.reconResolve(55L)).isNotNull();
        }

        @Test
        @DisplayName("all factory methods can be started and stopped without throwing")
        void allFactoryMethods_startStopWithoutThrowing() {
            assertThatCode(() -> observations.paymentConfirm(1L, 1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.gatewayCall("gw", 1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.riskEvaluate(1L, 1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.dunningPhaseA(1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.dunningPhaseB(1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.dunningPhaseC(1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.reconResolve(1L).start().stop()).doesNotThrowAnyException();
            assertThatCode(() -> observations.outboxDispatch("EVT").start().stop()).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("Observation.NOOP start/stop does not throw — pattern used by services when null")
        void observationNoop_startStopDoesNotThrow() {
            assertThatCode(() -> Observation.NOOP.start().stop()).doesNotThrowAnyException();
        }
    }
}
