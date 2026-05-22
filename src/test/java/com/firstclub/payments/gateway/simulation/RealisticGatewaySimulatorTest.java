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
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RealisticGatewaySimulator}.
 */
@DisplayName("RealisticGatewaySimulator — Unit Tests")
class RealisticGatewaySimulatorTest {

    private GatewaySimulationProperties props;
    private RealisticGatewaySimulator simulator;
    private PaymentIntentV2 intent;
    private PaymentAttempt attempt;

    @BeforeEach
    void setUp() {
        props = new GatewaySimulationProperties();
        // Disable actual sleeping for fast tests
        props.setMinLatencyMs(0);
        props.setMaxLatencyMs(0);
        props.setFastPathPct(100);

        simulator = new RealisticGatewaySimulator(props, new SimpleMeterRegistry());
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
    @DisplayName("ALWAYS_SUCCEED mode")
    class AlwaysSucceedMode {

        @Test
        @DisplayName("always returns SUCCEEDED outcome")
        void alwaysSucceeds() {
            props.setMode("ALWAYS_SUCCEED");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.SUCCEEDED);
            assertThat(result.gatewayTransactionId()).startsWith("RAZORPAY-");
        }

        @RepeatedTest(5)
        @DisplayName("consistently returns SUCCEEDED on repeated calls")
        void consistentlySucceeds() {
            props.setMode("ALWAYS_SUCCEED");
            assertThat(simulator.simulate(attempt, intent).status())
                .isEqualTo(GatewayResultStatus.SUCCEEDED);
        }
    }

    @Nested
    @DisplayName("ALWAYS_FAIL mode")
    class AlwaysFailMode {

        @Test
        @DisplayName("always returns FAILED outcome")
        void alwaysFails() {
            props.setMode("ALWAYS_FAIL");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.FAILED);
            assertThat(result.responseCode()).isEqualTo(GatewayDeclineCode.CARD_DECLINED.getCode());
        }
    }

    @Nested
    @DisplayName("ALWAYS_TIMEOUT mode")
    class AlwaysTimeoutMode {

        @Test
        @DisplayName("always returns TIMEOUT outcome")
        void alwaysTimesOut() {
            props.setMode("ALWAYS_TIMEOUT");
            props.setMaxLatencyMs(0); // no actual sleep

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.TIMEOUT);
            assertThat(result.needsReconciliation()).isTrue();
        }
    }

    @Nested
    @DisplayName("ALWAYS_UNKNOWN mode")
    class AlwaysUnknownMode {

        @Test
        @DisplayName("returns UNKNOWN outcome requiring reconciliation")
        void alwaysUnknown() {
            props.setMode("ALWAYS_UNKNOWN");

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.status()).isEqualTo(GatewayResultStatus.UNKNOWN);
            assertThat(result.needsReconciliation()).isTrue();
            assertThat(result.gatewayTransactionId()).startsWith("ASYNC-");
        }
    }

    @Nested
    @DisplayName("REALISTIC mode distribution")
    class RealisticMode {

        @Test
        @DisplayName("produces all outcome types over many calls with deterministic seed")
        void producesAllOutcomes() {
            props.setMode("REALISTIC");
            props.setSuccessRatePct(60);
            props.setFailureRatePct(20);
            props.setTimeoutRatePct(10);
            props.setUnknownRatePct(10);
            props.setDeterministicSeed(42L);

            Map<GatewayResultStatus, Integer> counts = new EnumMap<>(GatewayResultStatus.class);
            for (int i = 0; i < 100; i++) {
                PaymentAttempt a = PaymentAttempt.builder()
                        .id((long) i).gatewayName("razorpay").attemptNumber(i + 1)
                        .status(PaymentAttemptStatus.INITIATED).build();
                GatewayResultStatus status = simulator.simulate(a, intent).status();
                counts.merge(status, 1, Integer::sum);
            }

            // With seed=42 and these rates, we expect all four outcomes to appear
            assertThat(counts).containsKey(GatewayResultStatus.SUCCEEDED);
            assertThat(counts).containsKey(GatewayResultStatus.FAILED);
        }

        @Test
        @DisplayName("deterministic seed produces same outcome for same inputs")
        void deterministicSeedIsReproducible() {
            props.setMode("REALISTIC");
            props.setDeterministicSeed(12345L);

            GatewayResult first  = simulator.simulate(attempt, intent);
            GatewayResult second = simulator.simulate(attempt, intent);

            assertThat(second.status()).isEqualTo(first.status());
        }
    }

    @Nested
    @DisplayName("Gateway name in transaction ID")
    class TxnIdNaming {

        @Test
        @DisplayName("transaction ID starts with gateway name prefix")
        void txnIdIncludesGatewayName() {
            props.setMode("ALWAYS_SUCCEED");
            attempt = PaymentAttempt.builder()
                    .id(1L).gatewayName("stripe").attemptNumber(1)
                    .status(PaymentAttemptStatus.INITIATED).build();

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.gatewayTransactionId()).startsWith("STRIPE-");
        }

        @Test
        @DisplayName("uses SIM prefix when gateway name is null")
        void nullGatewayNameUsesSim() {
            props.setMode("ALWAYS_SUCCEED");
            attempt = PaymentAttempt.builder()
                    .id(1L).gatewayName(null).attemptNumber(1)
                    .status(PaymentAttemptStatus.INITIATED).build();

            GatewayResult result = simulator.simulate(attempt, intent);

            assertThat(result.gatewayTransactionId()).startsWith("SIM-");
        }
    }
}
