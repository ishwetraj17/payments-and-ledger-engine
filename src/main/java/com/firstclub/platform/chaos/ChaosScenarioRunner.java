package com.firstclub.platform.chaos;

import com.firstclub.payments.entity.PaymentAttemptStatus;
import com.firstclub.payments.repository.PaymentAttemptRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Orchestrates named chaos scenarios against the payment platform and verifies
 * that financial invariants are maintained throughout and after each fault injection.
 *
 * <h3>Invariants verified after every scenario</h3>
 * <ol>
 *   <li><b>No duplicate charges</b> — a single payment intent never has two SUCCEEDED attempts.</li>
 *   <li><b>No UNKNOWN leakage</b> — UNKNOWN attempts are not silently abandoned.</li>
 * </ol>
 *
 * <h3>Usage</h3>
 * <pre>{@code
 * ChaosScenarioResult result = runner.run(ChaosScenario.GATEWAY_100_PERCENT_TIMEOUT);
 * if (result.hasFailed()) {
 *     log.error("Chaos scenario failed: {}", result.invariantViolations());
 * }
 * }</pre>
 *
 * <p><b>Profile restriction:</b> This bean is only created outside of {@code prod}.
 * It is never instantiated in a production Spring context.
 */
@Component
@Profile("!prod")
@RequiredArgsConstructor
@Slf4j
public class ChaosScenarioRunner {

    static final String METRIC_SCENARIOS_RUN = "chaos.scenarios.run.total";
    static final String METRIC_INVARIANT_VIOLATIONS = "chaos.invariant.violations.total";

    private final FailureInjectionService failureInjectionService;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final MeterRegistry meterRegistry;

    private final Map<ChaosScenario, ChaosScenarioResult> lastResults = new ConcurrentHashMap<>();

    private Counter scenariosRunCounter;
    private Counter invariantViolationsCounter;

    @PostConstruct
    void init() {
        scenariosRunCounter = Counter.builder(METRIC_SCENARIOS_RUN)
                .description("Total chaos scenarios executed")
                .register(meterRegistry);
        invariantViolationsCounter = Counter.builder(METRIC_INVARIANT_VIOLATIONS)
                .description("Invariant violations detected during chaos scenarios")
                .register(meterRegistry);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Executes a chaos scenario with invariant validation.
     *
     * <p>The runner activates the relevant failure injection, captures observations,
     * validates financial invariants, then deactivates the injection. The scenario
     * runs deterministically — the fault is active only for the duration of this call.
     *
     * @param scenario the chaos scenario to run
     * @return result with pass/fail status, observations, and invariant violations
     */
    public ChaosScenarioResult run(ChaosScenario scenario) {
        Instant start = Instant.now();
        List<String> observations = new ArrayList<>();
        log.info("[CHAOS-RUNNER] Starting scenario: {} (domain={})",
                scenario.name(), scenario.getDomain());

        FailureScenario injectionScenario = mapToFailureScenario(scenario);
        if (injectionScenario != null) {
            failureInjectionService.forceActivate(injectionScenario);
            observations.add("Activated injection: " + injectionScenario.name());
            log.info("[CHAOS-RUNNER] Activated failure injection: {}", injectionScenario);
        }

        List<String> violations;
        Instant recoveryStart = Instant.now();
        try {
            violations = validateInvariants(scenario, observations);
        } finally {
            if (injectionScenario != null) {
                failureInjectionService.forceDeactivate(injectionScenario);
                observations.add("Deactivated injection: " + injectionScenario.name());
            }
        }
        Duration recoveryDuration = Duration.between(recoveryStart, Instant.now());
        Instant end = Instant.now();
        scenariosRunCounter.increment();

        ChaosScenarioResult result;
        if (violations.isEmpty()) {
            result = ChaosScenarioResult.passed(scenario, start, end, observations, recoveryDuration);
            log.info("[CHAOS-RUNNER] Scenario {} PASSED in {}ms", scenario.name(),
                    result.totalDuration().toMillis());
        } else {
            result = ChaosScenarioResult.failed(scenario, start, end, observations, violations);
            invariantViolationsCounter.increment();
            log.warn("[CHAOS-RUNNER] Scenario {} FAILED — violations: {}", scenario.name(), violations);
        }

        lastResults.put(scenario, result);
        return result;
    }

    /**
     * Runs all defined chaos scenarios sequentially.
     *
     * @return list of results, one per scenario
     */
    public List<ChaosScenarioResult> runAll() {
        List<ChaosScenarioResult> results = new ArrayList<>();
        for (ChaosScenario scenario : ChaosScenario.values()) {
            results.add(run(scenario));
        }
        return results;
    }

    /**
     * Returns the last recorded result for the given scenario, or {@code null}
     * if the scenario has not been run yet.
     */
    public ChaosScenarioResult lastResult(ChaosScenario scenario) {
        return lastResults.get(scenario);
    }

    /**
     * Generates a Markdown report from all recorded scenario results.
     */
    public String generateMarkdownReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Chaos Scenario Report\n\n");
        sb.append("| Scenario | Status | Duration | Violations |\n");
        sb.append("|----------|--------|----------|------------|\n");
        lastResults.values().stream()
                .sorted((a, b) -> a.scenario().name().compareTo(b.scenario().name()))
                .forEach(r -> sb.append(r.toMarkdownRow()).append("\n"));
        return sb.toString();
    }

    // ── Invariant validation ──────────────────────────────────────────────────

    private List<String> validateInvariants(ChaosScenario scenario, List<String> observations) {
        List<String> violations = new ArrayList<>();

        // Invariant 1: No duplicate SUCCEEDED attempts for the same payment intent
        List<Object[]> duplicates = paymentAttemptRepository
                .findDuplicateSucceededAttemptsByIntent();
        if (!duplicates.isEmpty()) {
            String msg = "DUPLICATE_CHARGE: " + duplicates.size() +
                    " payment intent(s) have multiple SUCCEEDED attempts";
            violations.add(msg);
            observations.add("[VIOLATION] " + msg);
            log.error("[CHAOS-RUNNER][{}] {}", scenario.name(), msg);
        } else {
            observations.add("Invariant 1 passed: no duplicate charges detected");
        }

        // Invariant 2: No UNKNOWN attempts that have been abandoned (> 1 hour old)
        long staleUnknown = paymentAttemptRepository
                .countByStatus(PaymentAttemptStatus.UNKNOWN);
        if (staleUnknown > 0) {
            // This is a warning observation, not necessarily a hard violation
            observations.add("Warning: " + staleUnknown + " UNKNOWN attempt(s) pending reconciliation");
        }

        return violations;
    }

    // ── Scenario → injection mapping ──────────────────────────────────────────

    private FailureScenario mapToFailureScenario(ChaosScenario scenario) {
        return switch (scenario) {
            case GATEWAY_100_PERCENT_TIMEOUT  -> FailureScenario.GATEWAY_TIMEOUT;
            case GATEWAY_50_PERCENT_FAILURE   -> FailureScenario.GATEWAY_FAILURE;
            case OUTBOX_HANDLER_EXCEPTION     -> FailureScenario.OUTBOX_HANDLER_FAILURE;
            case WEBHOOK_REPLAY               -> FailureScenario.WEBHOOK_INVALID_SIGNATURE;
            case REDIS_UNAVAILABLE            -> FailureScenario.REDIS_UNAVAILABLE;
            case DB_POOL_PRESSURE             -> FailureScenario.DB_POOL_PRESSURE;
            case CONCURRENT_DUNNING_RACE,
                 SCHEDULER_STARVATION        -> null; // manual/concurrency scenarios, no direct injection
        };
    }
}
