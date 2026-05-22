package com.firstclub.platform.slo;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Periodic SLO enforcement job.
 *
 * <p>Every 60 seconds, evaluates all registered SLOs and emits Micrometer counters
 * for each breach or at-risk state.  Prometheus alerting rules fire on these
 * counters without needing Grafana query logic.
 *
 * <h3>Metrics emitted</h3>
 * <ul>
 *   <li>{@code slo.breach.alert.total{slo}} — incremented each cycle an SLO is BREACHED.</li>
 *   <li>{@code slo.at_risk.alert.total{slo}} — incremented each cycle an SLO is AT_RISK.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SloEnforcementScheduler {

    private final SloStatusService sloStatusService;
    private final MeterRegistry    meterRegistry;

    @Scheduled(fixedRate = 60_000, initialDelay = 60_000)
    public void checkSlos() {
        List<SloStatusEntry> statuses = sloStatusService.getAllSloStatuses();

        for (SloStatusEntry entry : statuses) {
            switch (entry.status()) {
                case BREACHED -> {
                    meterRegistry.counter("slo.breach.alert.total", "slo", entry.sloId()).increment();
                    log.warn("[SLO-BREACH] slo={} value={} target={}",
                            entry.sloId(), entry.currentValue(), entry.targetPercent());
                }
                case AT_RISK -> {
                    meterRegistry.counter("slo.at_risk.alert.total", "slo", entry.sloId()).increment();
                    log.warn("[SLO-AT-RISK] slo={} value={} target={}",
                            entry.sloId(), entry.currentValue(), entry.targetPercent());
                }
                default -> { /* MEETING or INSUFFICIENT_DATA: no action */ }
            }
        }
    }
}
