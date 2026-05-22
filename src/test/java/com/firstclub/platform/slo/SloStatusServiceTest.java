package com.firstclub.platform.slo;

import com.firstclub.payments.repository.DeadLetterMessageRepository;
import com.firstclub.platform.metrics.FinancialMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SloStatusServiceTest {

    @Mock FinancialMetrics            financialMetrics;
    @Mock DeadLetterMessageRepository deadLetterRepo;
    @Mock Counter                     paymentSuccess;
    @Mock Counter                     paymentFailure;
    @Mock Counter                     refundCompleted;
    @Mock Counter                     refundFailed;
    @Mock Counter                     dunningSuccess;
    @Mock Counter                     dunningExhausted;
    @Mock Timer                       paymentCaptureLatency;
    @Mock Timer                       webhookDeliveryLatency;

    SloStatusService service;

    @BeforeEach
    void setUp() {
        service = new SloStatusService(financialMetrics, deadLetterRepo);
        when(financialMetrics.getPaymentSuccess()).thenReturn(paymentSuccess);
        when(financialMetrics.getPaymentFailure()).thenReturn(paymentFailure);
        when(financialMetrics.getRefundCompleted()).thenReturn(refundCompleted);
        when(financialMetrics.getRefundFailed()).thenReturn(refundFailed);
        when(financialMetrics.getDunningSuccess()).thenReturn(dunningSuccess);
        when(financialMetrics.getDunningExhausted()).thenReturn(dunningExhausted);
        when(financialMetrics.getPaymentCaptureLatency()).thenReturn(paymentCaptureLatency);
        when(financialMetrics.getWebhookDeliveryLatency()).thenReturn(webhookDeliveryLatency);
        // default DLQ
        when(deadLetterRepo.count()).thenReturn(0L);
        // default timers: no data
        when(paymentCaptureLatency.count()).thenReturn(0L);
        when(webhookDeliveryLatency.count()).thenReturn(0L);
    }

    // ── Payment success rate ─────────────────────────────────────────────────

    @Test
    void paymentSuccessRate_meeting() {
        when(paymentSuccess.count()).thenReturn(95.0);
        when(paymentFailure.count()).thenReturn(5.0);

        SloStatusEntry entry = findEntry("payment.success.rate");

        assertThat(entry.status()).isEqualTo(SloStatus.MEETING);
        assertThat(entry.currentValue()).isGreaterThanOrEqualTo(95.0);
    }

    @Test
    void paymentSuccessRate_atRisk() {
        when(paymentSuccess.count()).thenReturn(92.0);
        when(paymentFailure.count()).thenReturn(8.0);

        SloStatusEntry entry = findEntry("payment.success.rate");

        assertThat(entry.status()).isEqualTo(SloStatus.AT_RISK);
    }

    @Test
    void paymentSuccessRate_breached() {
        when(paymentSuccess.count()).thenReturn(80.0);
        when(paymentFailure.count()).thenReturn(20.0);

        SloStatusEntry entry = findEntry("payment.success.rate");

        assertThat(entry.status()).isEqualTo(SloStatus.BREACHED);
    }

    @Test
    void paymentSuccessRate_insufficientData_whenNoAttempts() {
        when(paymentSuccess.count()).thenReturn(0.0);
        when(paymentFailure.count()).thenReturn(0.0);

        SloStatusEntry entry = findEntry("payment.success.rate");

        assertThat(entry.status()).isEqualTo(SloStatus.INSUFFICIENT_DATA);
        assertThat(entry.currentValue()).isNull();
    }

    // ── DLQ ceiling ─────────────────────────────────────────────────────────

    @Test
    void dlqCeiling_meeting() {
        when(deadLetterRepo.count()).thenReturn(30L);

        SloStatusEntry entry = findEntry("outbox.dlq.ceiling");

        assertThat(entry.status()).isEqualTo(SloStatus.MEETING);
        assertThat(entry.currentValue()).isEqualTo(30.0);
    }

    @Test
    void dlqCeiling_atRisk() {
        when(deadLetterRepo.count()).thenReturn(75L);

        SloStatusEntry entry = findEntry("outbox.dlq.ceiling");

        assertThat(entry.status()).isEqualTo(SloStatus.AT_RISK);
    }

    @Test
    void dlqCeiling_breached() {
        when(deadLetterRepo.count()).thenReturn(150L);

        SloStatusEntry entry = findEntry("outbox.dlq.ceiling");

        assertThat(entry.status()).isEqualTo(SloStatus.BREACHED);
    }

    // ── Payment capture latency ──────────────────────────────────────────────

    @Test
    void paymentCaptureLatency_meeting() {
        when(paymentCaptureLatency.count()).thenReturn(100L);
        when(paymentCaptureLatency.mean(TimeUnit.MILLISECONDS)).thenReturn(1500.0);

        SloStatusEntry entry = findEntry("payment.capture.p95");

        assertThat(entry.status()).isEqualTo(SloStatus.MEETING);
    }

    @Test
    void paymentCaptureLatency_atRisk() {
        when(paymentCaptureLatency.count()).thenReturn(50L);
        when(paymentCaptureLatency.mean(TimeUnit.MILLISECONDS)).thenReturn(4000.0);

        SloStatusEntry entry = findEntry("payment.capture.p95");

        assertThat(entry.status()).isEqualTo(SloStatus.AT_RISK);
    }

    @Test
    void paymentCaptureLatency_breached() {
        when(paymentCaptureLatency.count()).thenReturn(50L);
        when(paymentCaptureLatency.mean(TimeUnit.MILLISECONDS)).thenReturn(6000.0);

        SloStatusEntry entry = findEntry("payment.capture.p95");

        assertThat(entry.status()).isEqualTo(SloStatus.BREACHED);
    }

    @Test
    void paymentCaptureLatency_insufficientData() {
        when(paymentCaptureLatency.count()).thenReturn(0L);

        SloStatusEntry entry = findEntry("payment.capture.p95");

        assertThat(entry.status()).isEqualTo(SloStatus.INSUFFICIENT_DATA);
    }

    // ── Overall status ───────────────────────────────────────────────────────

    @Test
    void overallStatus_healthy_whenAllMeeting() {
        when(paymentSuccess.count()).thenReturn(95.0);
        when(paymentFailure.count()).thenReturn(5.0);
        when(refundCompleted.count()).thenReturn(100.0);
        when(refundFailed.count()).thenReturn(0.0);
        when(dunningSuccess.count()).thenReturn(0.0);
        when(dunningExhausted.count()).thenReturn(0.0);
        when(deadLetterRepo.count()).thenReturn(0L);

        assertThat(service.overallSloStatus()).isEqualTo("HEALTHY");
    }

    @Test
    void overallStatus_critical_whenAnyBreached() {
        when(paymentSuccess.count()).thenReturn(50.0);
        when(paymentFailure.count()).thenReturn(50.0); // 50% — BREACHED

        assertThat(service.overallSloStatus()).isEqualTo("CRITICAL");
    }

    @Test
    void getAllSloStatuses_returns6Entries() {
        List<SloStatusEntry> statuses = service.getAllSloStatuses();

        assertThat(statuses).hasSize(6);
    }

    // ── Helper ───────────────────────────────────────────────────────────────

    private SloStatusEntry findEntry(String sloId) {
        return service.getAllSloStatuses().stream()
                .filter(e -> sloId.equals(e.sloId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No SLO entry for: " + sloId));
    }
}
