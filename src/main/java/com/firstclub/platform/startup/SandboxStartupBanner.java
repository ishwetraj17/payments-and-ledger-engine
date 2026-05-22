package com.firstclub.platform.startup;

import com.firstclub.platform.chaos.FailureInjectionProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Logs a prominent startup banner when running outside production.
 *
 * <p>Active on any profile except {@code prod} and {@code staging}. The banner is
 * printed after all beans are initialized so it reflects the final resolved config.
 */
@Component
@Profile("!prod & !staging")
@Order(10)
@RequiredArgsConstructor
@Slf4j
public class SandboxStartupBanner implements ApplicationRunner {

    private final FailureInjectionProperties failureInjectionProperties;

    @Override
    public void run(ApplicationArguments args) {
        String line = "=".repeat(66);
        StringBuilder sb = new StringBuilder("\n");
        sb.append(line).append("\n");
        sb.append("  !! FIRSTCLUB PAYMENT PLATFORM -- SANDBOX MODE !!").append("\n");
        sb.append("  NO REAL MONEY MOVES IN THIS ENVIRONMENT").append("\n");
        sb.append("  Simulated gateway: ACTIVE (all charges are synthetic)").append("\n");
        sb.append(line).append("\n");

        if (failureInjectionProperties.isEnabled()) {
            sb.append("  [FAILURE INJECTION ENABLED]").append("\n");
            sb.append("    Gateway timeout rate : ")
              .append(failureInjectionProperties.getGatewayTimeoutRatePct()).append("%\n");
            sb.append("    Gateway failure rate : ")
              .append(failureInjectionProperties.getGatewayFailureRatePct()).append("%\n");
            sb.append("    Gateway latency (ms) : ")
              .append(failureInjectionProperties.getGatewayLatencyMs()).append("\n");
            sb.append("    Outbox handler fail  : ")
              .append(failureInjectionProperties.getOutboxHandlerFailureRatePct()).append("%\n");
        } else {
            sb.append("  Failure injection    : DISABLED (safe for load testing)").append("\n");
        }

        sb.append(line).append("\n");
        sb.append("  Chaos API : POST /internal/chaos/activate/{SCENARIO}").append("\n");
        sb.append("  Metrics   : http://localhost:8080/actuator/prometheus").append("\n");
        sb.append("  Grafana   : http://localhost:3000  (admin/admin)").append("\n");
        sb.append("  Tempo     : http://localhost:3000 -> Explore -> Tempo").append("\n");
        sb.append(line).append("\n");

        log.warn("{}", sb);
    }
}
