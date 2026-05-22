package com.firstclub.platform.chaos;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Profile-gated failure injection service for chaos engineering and resilience testing.
 *
 * <h3>Production safety guarantee</h3>
 * This bean is annotated {@code @Profile("!prod")} and will never be instantiated in a
 * production Spring context. Any code path that references this service via
 * {@code @Autowired(required = false)} will receive {@code null} in production, which
 * callers must handle as "no injection".
 *
 * <h3>Injection modes</h3>
 * <ul>
 *   <li><b>Probabilistic</b> — rate-based (0–100%) per scenario, configured via
 *       {@link FailureInjectionProperties}. Each call to {@link #shouldInject} rolls
 *       a random number against the configured rate.</li>
 *   <li><b>Deterministic</b> — force a scenario active or inactive via
 *       {@link #forceActivate} / {@link #forceDeactivate}. Deterministic overrides
 *       take precedence over probabilistic rates.</li>
 * </ul>
 *
 * <h3>Observability</h3>
 * Every injection activation emits a {@code failure.injection.activations} counter
 * tagged with the scenario name and domain, making injections visible in Prometheus
 * and Grafana.
 */
@Service
@Profile("!prod")
@RequiredArgsConstructor
@Slf4j
public class FailureInjectionService {

    static final String METRIC_ACTIVATIONS = "failure.injection.activations";

    private final FailureInjectionProperties properties;
    private final MeterRegistry meterRegistry;

    private final Map<FailureScenario, Counter> activationCounters = new EnumMap<>(FailureScenario.class);
    private final Set<FailureScenario> forcedActive =
            Collections.synchronizedSet(EnumSet.noneOf(FailureScenario.class));
    private final Set<FailureScenario> forcedInactive =
            Collections.synchronizedSet(EnumSet.noneOf(FailureScenario.class));

    @PostConstruct
    void init() {
        for (FailureScenario scenario : FailureScenario.values()) {
            activationCounters.put(scenario,
                Counter.builder(METRIC_ACTIVATIONS)
                    .description("Count of injected failure activations per chaos scenario")
                    .tag("scenario", scenario.name().toLowerCase())
                    .tag("domain", scenario.getDomain())
                    .register(meterRegistry));
        }
        log.info("[CHAOS] FailureInjectionService initialized (enabled={})", properties.isEnabled());
    }

    // ── Primary API ────────────────────────────────────────────────────────────

    /**
     * Evaluates whether a failure should be injected for the given scenario.
     *
     * <p>Returns {@code true} if:
     * <ol>
     *   <li>The master switch ({@code app.failure-injection.enabled}) is true, AND</li>
     *   <li>The scenario is forced-active, OR the probabilistic rate check fires.</li>
     * </ol>
     *
     * @param scenario the fault scenario to evaluate
     * @return {@code true} if the caller should simulate a failure
     */
    public boolean shouldInject(FailureScenario scenario) {
        if (!properties.isEnabled()) {
            return false;
        }
        if (forcedInactive.contains(scenario)) {
            return false;
        }
        if (forcedActive.contains(scenario)) {
            recordActivation(scenario);
            return true;
        }
        int ratePct = getConfiguredRate(scenario);
        if (ratePct <= 0) {
            return false;
        }
        boolean inject = ThreadLocalRandom.current().nextInt(100) < ratePct;
        if (inject) {
            recordActivation(scenario);
        }
        return inject;
    }

    /**
     * Returns the configured artificial latency in milliseconds for gateway calls.
     * Returns 0 when not enabled.
     */
    public int getGatewayLatencyMs() {
        return properties.isEnabled() ? properties.getGatewayLatencyMs() : 0;
    }

    // ── Admin control ──────────────────────────────────────────────────────────

    /** Force a scenario to always inject (overrides probabilistic rate). */
    public void forceActivate(FailureScenario scenario) {
        forcedInactive.remove(scenario);
        forcedActive.add(scenario);
        log.warn("[CHAOS] Force-activated scenario: {}", scenario);
    }

    /** Force a scenario to never inject (overrides probabilistic rate). */
    public void forceDeactivate(FailureScenario scenario) {
        forcedActive.remove(scenario);
        forcedInactive.add(scenario);
        log.info("[CHAOS] Force-deactivated scenario: {}", scenario);
    }

    /** Clear all forced overrides, reverting to probabilistic rates. */
    public void clearForces() {
        forcedActive.clear();
        forcedInactive.clear();
        log.info("[CHAOS] All forced scenario overrides cleared");
    }

    // ── State query ────────────────────────────────────────────────────────────

    public boolean isEnabled() { return properties.isEnabled(); }

    /** Returns a snapshot of all scenarios and their current effective state. */
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new ConcurrentHashMap<>();
        status.put("enabled", properties.isEnabled());
        status.put("forcedActive", forcedActive.stream().map(Enum::name).toList());
        status.put("forcedInactive", forcedInactive.stream().map(Enum::name).toList());
        Map<String, Integer> rates = new ConcurrentHashMap<>();
        for (FailureScenario s : FailureScenario.values()) {
            rates.put(s.name(), getConfiguredRate(s));
        }
        status.put("configuredRates", rates);
        return status;
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    private int getConfiguredRate(FailureScenario scenario) {
        return switch (scenario) {
            case GATEWAY_TIMEOUT          -> properties.getGatewayTimeoutRatePct();
            case GATEWAY_FAILURE          -> properties.getGatewayFailureRatePct();
            case GATEWAY_LATENCY          -> properties.getGatewayLatencyMs() > 0 ? 100 : 0;
            case WEBHOOK_INVALID_SIGNATURE -> properties.getWebhookInvalidSigRatePct();
            case OUTBOX_HANDLER_FAILURE   -> properties.getOutboxHandlerFailureRatePct();
            case REDIS_UNAVAILABLE        -> properties.isRedisSimulatedUnavailable() ? 100 : 0;
            case DB_POOL_PRESSURE         -> properties.isDbSimulatedPoolPressure() ? 100 : 0;
        };
    }

    private void recordActivation(FailureScenario scenario) {
        activationCounters.get(scenario).increment();
        log.debug("[CHAOS] Injecting failure: scenario={} domain={}", scenario, scenario.getDomain());
    }
}
