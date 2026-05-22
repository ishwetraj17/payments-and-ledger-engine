package com.firstclub.platform.chaos;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Immutable result record produced by {@link ChaosScenarioRunner} after a chaos scenario completes.
 *
 * <h3>Invariant verification</h3>
 * {@link #invariantViolations()} contains zero entries when all safety invariants
 * (no duplicate charges, ledger consistency, eventual reconciliation, outbox recovery,
 * idempotency preservation) are confirmed.
 */
public record ChaosScenarioResult(
    ChaosScenario scenario,
    Instant startTime,
    Instant endTime,
    boolean passed,
    List<String> observations,
    List<String> invariantViolations,
    Duration recoveryDuration
) {

    public boolean hasFailed() { return !passed; }

    public Duration totalDuration() {
        return Duration.between(startTime, endTime);
    }

    /** Convenience factory for a passed result. */
    public static ChaosScenarioResult passed(
            ChaosScenario scenario,
            Instant start,
            Instant end,
            List<String> observations,
            Duration recoveryDuration) {
        return new ChaosScenarioResult(scenario, start, end, true,
            observations, List.of(), recoveryDuration);
    }

    /** Convenience factory for a failed result. */
    public static ChaosScenarioResult failed(
            ChaosScenario scenario,
            Instant start,
            Instant end,
            List<String> observations,
            List<String> violations) {
        return new ChaosScenarioResult(scenario, start, end, false,
            observations, violations, Duration.ZERO);
    }

    /** Generates a markdown summary row for the chaos report. */
    public String toMarkdownRow() {
        String status = passed ? ":white_check_mark: PASS" : ":x: FAIL";
        String duration = String.format("%.1fs", totalDuration().toMillis() / 1000.0);
        return String.format("| %s | %s | %s | %s |",
            scenario.name(), status, duration,
            invariantViolations.isEmpty() ? "—" : String.join("; ", invariantViolations));
    }
}
