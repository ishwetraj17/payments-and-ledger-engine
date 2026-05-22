package com.firstclub.platform.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SloMetrics}.
 */
@DisplayName("SloMetrics — Unit Tests")
class SloMetricsTest {

    private MeterRegistry meterRegistry;
    private SloMetrics sloMetrics;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        sloMetrics = new SloMetrics(meterRegistry);
        sloMetrics.init();
    }

    @Nested
    @DisplayName("Counter registration")
    class CounterRegistration {

        @Test
        @DisplayName("payment confirm P99 breach counter is registered")
        void paymentConfirmP99BreachCounter_isRegistered() {
            Counter counter = meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_P99_BREACH).counter();
            assertThat(counter).isNotNull();
        }

        @Test
        @DisplayName("payment confirm error budget counter is registered")
        void paymentConfirmErrorBudgetCounter_isRegistered() {
            Counter counter = meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_ERROR_BUDGET).counter();
            assertThat(counter).isNotNull();
        }

        @Test
        @DisplayName("webhook P99 breach counter is registered")
        void webhookP99BreachCounter_isRegistered() {
            Counter counter = meterRegistry.find(SloMetrics.WEBHOOK_P99_BREACH).counter();
            assertThat(counter).isNotNull();
        }

        @Test
        @DisplayName("dunning recovery failure counter is registered")
        void dunningRecoveryFailureCounter_isRegistered() {
            Counter counter = meterRegistry.find(SloMetrics.DUNNING_RECOVERY_FAILURE).counter();
            assertThat(counter).isNotNull();
        }
    }

    @Nested
    @DisplayName("Gauge registration")
    class GaugeRegistration {

        @Test
        @DisplayName("payment confirm P99 target gauge is registered with default value")
        void paymentConfirmTargetGauge_isRegisteredWithDefault() {
            Gauge gauge = meterRegistry.find("slo.target.payment_confirm_p99_ms").gauge();
            assertThat(gauge).isNotNull();
            assertThat(gauge.value()).isEqualTo(3000.0);
        }

        @Test
        @DisplayName("webhook processing P99 target gauge is registered with default value")
        void webhookTargetGauge_isRegisteredWithDefault() {
            Gauge gauge = meterRegistry.find("slo.target.webhook_processing_p99_ms").gauge();
            assertThat(gauge).isNotNull();
            assertThat(gauge.value()).isEqualTo(1000.0);
        }

        @Test
        @DisplayName("dunning recovery target gauge is registered with default value")
        void dunningRecoveryTargetGauge_isRegisteredWithDefault() {
            Gauge gauge = meterRegistry.find("slo.target.dunning_recovery_success_rate_pct").gauge();
            assertThat(gauge).isNotNull();
            assertThat(gauge.value()).isEqualTo(95.0);
        }
    }

    @Nested
    @DisplayName("Breach recording")
    class BreachRecording {

        @Test
        @DisplayName("recordPaymentConfirmP99Breach increments the counter")
        void recordPaymentConfirmP99Breach_incrementsCounter() {
            sloMetrics.recordPaymentConfirmP99Breach(4500);
            sloMetrics.recordPaymentConfirmP99Breach(5000);

            double count = meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_P99_BREACH)
                    .counter().count();
            assertThat(count).isEqualTo(2.0);
        }

        @Test
        @DisplayName("recordPaymentConfirmErrorBudgetConsumed increments the counter")
        void recordPaymentConfirmErrorBudgetConsumed_incrementsCounter() {
            sloMetrics.recordPaymentConfirmErrorBudgetConsumed();
            sloMetrics.recordPaymentConfirmErrorBudgetConsumed();
            sloMetrics.recordPaymentConfirmErrorBudgetConsumed();

            double count = meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_ERROR_BUDGET)
                    .counter().count();
            assertThat(count).isEqualTo(3.0);
        }

        @Test
        @DisplayName("recordWebhookP99Breach increments the counter")
        void recordWebhookP99Breach_incrementsCounter() {
            sloMetrics.recordWebhookP99Breach(1500);

            double count = meterRegistry.find(SloMetrics.WEBHOOK_P99_BREACH)
                    .counter().count();
            assertThat(count).isEqualTo(1.0);
        }

        @Test
        @DisplayName("recordDunningRecoveryFailure increments the counter")
        void recordDunningRecoveryFailure_incrementsCounter() {
            sloMetrics.recordDunningRecoveryFailure();
            sloMetrics.recordDunningRecoveryFailure();

            double count = meterRegistry.find(SloMetrics.DUNNING_RECOVERY_FAILURE)
                    .counter().count();
            assertThat(count).isEqualTo(2.0);
        }

        @Test
        @DisplayName("counters start at zero")
        void allCounters_startAtZero() {
            assertThat(meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_P99_BREACH).counter().count())
                    .isZero();
            assertThat(meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_ERROR_BUDGET).counter().count())
                    .isZero();
            assertThat(meterRegistry.find(SloMetrics.WEBHOOK_P99_BREACH).counter().count())
                    .isZero();
            assertThat(meterRegistry.find(SloMetrics.DUNNING_RECOVERY_FAILURE).counter().count())
                    .isZero();
        }

        @Test
        @DisplayName("each breach method is independent — others remain zero")
        void breachMethods_areIndependent() {
            sloMetrics.recordPaymentConfirmP99Breach(9999);

            assertThat(meterRegistry.find(SloMetrics.PAYMENT_CONFIRM_P99_BREACH).counter().count())
                    .isEqualTo(1.0);
            assertThat(meterRegistry.find(SloMetrics.WEBHOOK_P99_BREACH).counter().count())
                    .isZero();
            assertThat(meterRegistry.find(SloMetrics.DUNNING_RECOVERY_FAILURE).counter().count())
                    .isZero();
        }
    }

    @Nested
    @DisplayName("Accessor methods")
    class Accessors {

        @Test
        @DisplayName("getPaymentConfirmTargetP99Ms returns default 3000")
        void getPaymentConfirmTargetP99Ms_returnsDefault() {
            assertThat(sloMetrics.getPaymentConfirmTargetP99Ms()).isEqualTo(3000L);
        }

        @Test
        @DisplayName("getWebhookTargetP99Ms returns default 1000")
        void getWebhookTargetP99Ms_returnsDefault() {
            assertThat(sloMetrics.getWebhookTargetP99Ms()).isEqualTo(1000L);
        }

        @Test
        @DisplayName("getDunningRecoveryTargetSuccessRatePct returns default 95")
        void getDunningRecoveryTargetSuccessRatePct_returnsDefault() {
            assertThat(sloMetrics.getDunningRecoveryTargetSuccessRatePct()).isEqualTo(95.0);
        }
    }
}
