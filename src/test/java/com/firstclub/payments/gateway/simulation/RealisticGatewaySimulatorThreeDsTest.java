package com.firstclub.payments.gateway.simulation;

import com.firstclub.customer.entity.Customer;
import com.firstclub.merchant.entity.MerchantAccount;
import com.firstclub.payments.entity.CaptureMode;
import com.firstclub.payments.entity.PaymentAttempt;
import com.firstclub.payments.entity.PaymentAttemptStatus;
import com.firstclub.payments.entity.PaymentIntentStatusV2;
import com.firstclub.payments.entity.PaymentIntentV2;
import com.firstclub.payments.gateway.GatewayResult;
import com.firstclub.payments.gateway.GatewayResultStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RealisticGatewaySimulator — 3DS / SCA Tests")
class RealisticGatewaySimulatorThreeDsTest {

    private GatewaySimulationProperties props;
    private RealisticGatewaySimulator simulator;
    private SimpleMeterRegistry meterRegistry;
    private PaymentIntentV2 intent;
    private PaymentAttempt attempt;

    @BeforeEach
    void setUp() {
        props = new GatewaySimulationProperties();
        props.setMinLatencyMs(0);
        props.setMaxLatencyMs(0);
        props.setFastPathPct(100);
        props.setDeterministicSeed(42L);

        meterRegistry = new SimpleMeterRegistry();
        simulator = new RealisticGatewaySimulator(props, meterRegistry);
        simulator.init();

        MerchantAccount merchant = MerchantAccount.builder()
                .id(1L).merchantCode("M1").legalName("Test").build();
        Customer customer = Customer.builder()
                .id(5L).merchant(merchant).email("c@test.com").build();

        intent = PaymentIntentV2.builder()
                .id(100L)
                .merchant(merchant)
                .customer(customer)
                .amount(new BigDecimal("999.00"))
                .currency("INR")
                .status(PaymentIntentStatusV2.REQUIRES_CONFIRMATION)
                .captureMode(CaptureMode.AUTO)
                .build();

        attempt = PaymentAttempt.builder()
                .id(1L)
                .gatewayName("razorpay")
                .attemptNumber(1)
                .status(PaymentAttemptStatus.INITIATED)
                .build();
    }

    @Nested
    @DisplayName("ALWAYS_REQUIRES_ACTION mode")
    class AlwaysRequiresActionMode {

        @Test
        @DisplayName("returns UNKNOWN status for 3DS redirect")
        void returnsUnknownStatus() {
            props.setMode("ALWAYS_REQUIRES_ACTION");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.UNKNOWN);
        }

        @Test
        @DisplayName("response code is 3ds_challenge_required")
        void responseCodeIs3dsChallenge() {
            props.setMode("ALWAYS_REQUIRES_ACTION");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.responseCode()).isEqualTo("3ds_challenge_required");
        }

        @Test
        @DisplayName("transaction ID has 3DS prefix")
        void txnIdHas3dsPrefix() {
            props.setMode("ALWAYS_REQUIRES_ACTION");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.gatewayTransactionId()).startsWith("3DS-");
        }

        @Test
        @DisplayName("result requires reconciliation")
        void requiresReconciliation() {
            props.setMode("ALWAYS_REQUIRES_ACTION");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.needsReconciliation()).isTrue();
        }

        @Test
        @DisplayName("increments REQUIRES_ACTION metric counter")
        void incrementsCounter() {
            props.setMode("ALWAYS_REQUIRES_ACTION");

            simulator.simulate(attempt, intent);
            simulator.simulate(attempt, intent);

            double count = meterRegistry.counter(
                    RealisticGatewaySimulator.METRIC_OUTCOMES, "outcome", "REQUIRES_ACTION").count();
            assertThat(count).isEqualTo(2.0);
        }
    }

    @Nested
    @DisplayName("REALISTIC mode with 3DS rate")
    class RealisticModeThreeDs {

        @Test
        @DisplayName("threeDsRatePct=100 always returns requires-action result")
        void fullRateAlwaysTriggersThreeDs() {
            props.setMode("REALISTIC");
            props.setThreeDsRatePct(100);

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.UNKNOWN);
            assertThat(result.responseCode()).isEqualTo("3ds_challenge_required");
        }

        @Test
        @DisplayName("threeDsRatePct=0 never triggers 3DS (default)")
        void zeroRateNeverTriggersThreeDs() {
            props.setMode("REALISTIC");
            props.setThreeDsRatePct(0);
            props.setSuccessRatePct(100);

            // With 100% success and 0% 3DS, every call must succeed
            for (int i = 0; i < 20; i++) {
                PaymentAttempt a = PaymentAttempt.builder()
                        .id((long) i).gatewayName("razorpay").attemptNumber(i + 1)
                        .status(PaymentAttemptStatus.INITIATED).build();
                GatewayResult result = simulator.simulate(a, intent);
                assertThat(result.status()).isEqualTo(GatewayResultStatus.SUCCEEDED);
            }
        }

        @Test
        @DisplayName("deterministic seed produces same 3DS outcome for same inputs")
        void deterministicSeedIsReproducible() {
            props.setMode("REALISTIC");
            props.setThreeDsRatePct(50);
            props.setDeterministicSeed(99L);

            GatewayResult first  = simulator.simulate(attempt, intent);
            GatewayResult second = simulator.simulate(attempt, intent);

            assertThat(second.status()).isEqualTo(first.status());
            assertThat(second.responseCode()).isEqualTo(first.responseCode());
        }
    }

    @Nested
    @DisplayName("GatewayResult.requiresAction factory")
    class RequiresActionFactory {

        @Test
        @DisplayName("status is UNKNOWN")
        void statusIsUnknown() {
            GatewayResult r = GatewayResult.requiresAction("3DS-TXN123", 150L);
            assertThat(r.status()).isEqualTo(GatewayResultStatus.UNKNOWN);
        }

        @Test
        @DisplayName("response code is 3ds_challenge_required")
        void responseCode() {
            GatewayResult r = GatewayResult.requiresAction("3DS-TXN123", 150L);
            assertThat(r.responseCode()).isEqualTo("3ds_challenge_required");
        }

        @Test
        @DisplayName("gateway transaction ID is set")
        void txnIdIsSet() {
            GatewayResult r = GatewayResult.requiresAction("3DS-TXN123", 150L);
            assertThat(r.gatewayTransactionId()).isEqualTo("3DS-TXN123");
        }

        @Test
        @DisplayName("latency is preserved")
        void latencyPreserved() {
            GatewayResult r = GatewayResult.requiresAction("3DS-TXN123", 250L);
            assertThat(r.latencyMs()).isEqualTo(250L);
        }

        @Test
        @DisplayName("needsReconciliation returns true")
        void needsReconciliation() {
            GatewayResult r = GatewayResult.requiresAction("3DS-TXN123", 100L);
            assertThat(r.needsReconciliation()).isTrue();
        }
    }

    @Nested
    @DisplayName("GatewayDeclineCode — 3DS codes")
    class ThreeDsDeclineCodes {

        @Test
        @DisplayName("THREE_DS_REQUIRED has correct code string")
        void threeDsRequiredCode() {
            assertThat(GatewayDeclineCode.THREE_DS_REQUIRED.getCode())
                    .isEqualTo("3ds_required");
        }

        @Test
        @DisplayName("THREE_DS_CHALLENGE_FAILED has correct code string")
        void threeDsFailedCode() {
            assertThat(GatewayDeclineCode.THREE_DS_CHALLENGE_FAILED.getCode())
                    .isEqualTo("3ds_challenge_failed");
        }

        @Test
        @DisplayName("THREE_DS_REQUIRED is not retriable")
        void threeDsRequiredNotRetriable() {
            assertThat(GatewayDeclineCode.THREE_DS_REQUIRED.isRetriable()).isFalse();
        }

        @Test
        @DisplayName("THREE_DS_CHALLENGE_FAILED is not retriable")
        void threeDsFailedNotRetriable() {
            assertThat(GatewayDeclineCode.THREE_DS_CHALLENGE_FAILED.isRetriable()).isFalse();
        }
    }
}
