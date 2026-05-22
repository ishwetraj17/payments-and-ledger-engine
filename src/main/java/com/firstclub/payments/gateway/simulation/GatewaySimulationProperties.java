package com.firstclub.payments.gateway.simulation;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration for the realistic gateway simulator.
 *
 * <p>Controlled via {@code app.gateway.simulation.*} properties.
 * The defaults model a realistic fintech gateway with ~85% success rate,
 * bimodal latency distribution, and occasional UNKNOWN outcomes.
 */
@Component
@ConfigurationProperties(prefix = "app.gateway.simulation")
@Getter
@Setter
public class GatewaySimulationProperties {

    /**
     * Simulation mode controlling how outcomes are distributed.
     * Values: REALISTIC, ALWAYS_SUCCEED, ALWAYS_FAIL, ALWAYS_TIMEOUT, ALWAYS_UNKNOWN,
     * ALWAYS_REQUIRES_ACTION
     */
    private String mode = "REALISTIC";

    /** Percentage (0–100) of calls that result in SUCCEEDED. */
    private int successRatePct = 85;

    /** Percentage (0–100) of calls that result in TIMEOUT (→ UNKNOWN reconciliation). */
    private int timeoutRatePct = 5;

    /** Percentage (0–100) of calls that result in a hard FAILED decline. */
    private int failureRatePct = 10;

    /**
     * Percentage (0–100) of calls that explicitly return UNKNOWN status
     * (gateway acknowledged but hasn't settled — distinct from timeout).
     */
    private int unknownRatePct = 3;

    /** Minimum simulated gateway latency in milliseconds. */
    private int minLatencyMs = 80;

    /** Maximum simulated gateway latency in milliseconds. */
    private int maxLatencyMs = 2200;

    /**
     * When {@code mode=REALISTIC}, controls the proportion of the simulated latency
     * that clusters around 200ms (fast path) vs 1500ms (slow path).
     */
    private int fastPathPct = 75;

    /**
     * Percentage (0–100) of REALISTIC-mode calls that trigger a 3DS/SCA challenge.
     * Applied before the success/failure/timeout roll — a 3DS hit short-circuits the
     * normal distribution and returns UNKNOWN with responseCode 3ds_challenge_required.
     * Default 0 (disabled) so existing test fixtures are unaffected.
     */
    private int threeDsRatePct = 0;

    /** Deterministic seed for reproducible simulation in tests (0 = random). */
    private long deterministicSeed = 0;
}
