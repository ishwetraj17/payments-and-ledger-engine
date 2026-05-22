package com.firstclub.platform.slo;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SloEnforcementSchedulerTest {

    @Mock SloStatusService sloStatusService;
    @Mock MeterRegistry    meterRegistry;
    @Mock Counter          alertCounter;

    SloEnforcementScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new SloEnforcementScheduler(sloStatusService, meterRegistry);
        when(meterRegistry.counter(anyString(), anyString(), anyString())).thenReturn(alertCounter);
    }

    @Test
    void noAction_whenAllMeeting() {
        when(sloStatusService.getAllSloStatuses()).thenReturn(List.of(
                entry("payment.success.rate", SloStatus.MEETING, 97.0),
                entry("outbox.dlq.ceiling",   SloStatus.MEETING, 5.0)
        ));

        scheduler.checkSlos();

        verify(meterRegistry, never()).counter(anyString(), any(String[].class));
        verify(alertCounter, never()).increment();
    }

    @Test
    void breachCounter_incrementedOnBreach() {
        when(sloStatusService.getAllSloStatuses()).thenReturn(List.of(
                entry("payment.success.rate", SloStatus.BREACHED, 80.0)
        ));

        scheduler.checkSlos();

        verify(meterRegistry).counter("slo.breach.alert.total", "slo", "payment.success.rate");
        verify(alertCounter).increment();
    }

    @Test
    void atRiskCounter_incrementedOnAtRisk() {
        when(sloStatusService.getAllSloStatuses()).thenReturn(List.of(
                entry("payment.success.rate", SloStatus.AT_RISK, 91.0)
        ));

        scheduler.checkSlos();

        verify(meterRegistry).counter("slo.at_risk.alert.total", "slo", "payment.success.rate");
        verify(alertCounter).increment();
    }

    @Test
    void insufficientData_triggersNoAlert() {
        when(sloStatusService.getAllSloStatuses()).thenReturn(List.of(
                entry("payment.capture.p95", SloStatus.INSUFFICIENT_DATA, null)
        ));

        scheduler.checkSlos();

        verify(alertCounter, never()).increment();
    }

    @Test
    void multipleBreaches_eachIncrementSeparateCounter() {
        when(sloStatusService.getAllSloStatuses()).thenReturn(List.of(
                entry("payment.success.rate", SloStatus.BREACHED, 80.0),
                entry("outbox.dlq.ceiling",   SloStatus.BREACHED, 200.0)
        ));

        scheduler.checkSlos();

        verify(meterRegistry).counter("slo.breach.alert.total", "slo", "payment.success.rate");
        verify(meterRegistry).counter("slo.breach.alert.total", "slo", "outbox.dlq.ceiling");
    }

    private static SloStatusEntry entry(String sloId, SloStatus status, Double value) {
        return new SloStatusEntry(sloId, sloId, 95.0, value, status, "since restart", "", LocalDateTime.now());
    }
}
