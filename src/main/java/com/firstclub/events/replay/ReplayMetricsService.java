package com.firstclub.events.replay;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Centralised Micrometer instrumentation for the replay pipeline.
 *
 * <h3>Counters</h3>
 * <ul>
 *   <li>{@code replay.started.total} — every call to {@code replayWithTracking()}</li>
 *   <li>{@code replay.completed.total{status=DONE|FAILED|CANCELLED}} — final state of each execution</li>
 *   <li>{@code replay.events.total{outcome=REPLAYED|BLOCKED|FAILED|DRY_RUN}} — per-event outcomes</li>
 *   <li>{@code replay.stuck.recovered.total} — executions force-failed by stuck-recovery scheduler</li>
 * </ul>
 *
 * <h3>Gauge</h3>
 * <ul>
 *   <li>{@code replay.active} — number of in-progress (RUNNING) executions tracked in-JVM</li>
 * </ul>
 *
 * <p>Alert on:
 * <ul>
 *   <li>{@code replay.completed.total{status="FAILED"}} rate ≥ 1/hour</li>
 *   <li>{@code replay.stuck.recovered.total} increasing</li>
 *   <li>{@code replay.active} ≥ 3 sustained (at concurrency cap)</li>
 * </ul>
 */
@Component
public class ReplayMetricsService {

    private final Counter startedCounter;
    private final Counter completedDone;
    private final Counter completedFailed;
    private final Counter completedCancelled;
    private final Counter completedPaused;
    private final Counter eventsReplayed;
    private final Counter eventsBlocked;
    private final Counter eventsFailed;
    private final Counter eventsDryRun;
    private final Counter stuckRecovered;
    private final AtomicLong activeReplays = new AtomicLong(0);

    public ReplayMetricsService(MeterRegistry registry) {
        startedCounter = Counter.builder("replay.started.total")
                .description("Total tracked replay executions started")
                .register(registry);

        completedDone = Counter.builder("replay.completed.total")
                .description("Replay executions that completed successfully")
                .tag("status", "DONE")
                .register(registry);

        completedFailed = Counter.builder("replay.completed.total")
                .description("Replay executions that failed")
                .tag("status", "FAILED")
                .register(registry);

        completedCancelled = Counter.builder("replay.completed.total")
                .description("Replay executions cancelled by operator")
                .tag("status", "CANCELLED")
                .register(registry);

        completedPaused = Counter.builder("replay.completed.total")
                .description("Replay executions paused by operator (resumable)")
                .tag("status", "PAUSED")
                .register(registry);

        eventsReplayed = Counter.builder("replay.events.total")
                .description("Individual events replayed (new event row created)")
                .tag("outcome", "REPLAYED")
                .register(registry);

        eventsBlocked = Counter.builder("replay.events.total")
                .description("Individual events blocked by safety policy")
                .tag("outcome", "BLOCKED")
                .register(registry);

        eventsFailed = Counter.builder("replay.events.total")
                .description("Individual events that threw an exception during replay")
                .tag("outcome", "FAILED")
                .register(registry);

        eventsDryRun = Counter.builder("replay.events.total")
                .description("Individual events counted in dry-run mode (not persisted)")
                .tag("outcome", "DRY_RUN")
                .register(registry);

        stuckRecovered = Counter.builder("replay.stuck.recovered.total")
                .description("RUNNING executions force-failed by the stuck-replay recovery scheduler")
                .register(registry);

        Gauge.builder("replay.active", activeReplays, AtomicLong::get)
                .description("In-JVM tracked replay executions currently RUNNING")
                .register(registry);
    }

    public void recordStarted()              { startedCounter.increment(); activeReplays.incrementAndGet(); }
    public void recordCompleted(String status) {
        activeReplays.decrementAndGet();
        switch (status) {
            case "DONE"      -> completedDone.increment();
            case "FAILED"    -> completedFailed.increment();
            case "CANCELLED" -> completedCancelled.increment();
            case "PAUSED"    -> completedPaused.increment();
            default          -> completedFailed.increment(); // treat unknown as failure
        }
    }
    public void recordEventOutcome(String outcome) {
        switch (outcome) {
            case "REPLAYED" -> eventsReplayed.increment();
            case "BLOCKED"  -> eventsBlocked.increment();
            case "FAILED"   -> eventsFailed.increment();
            case "DRY_RUN"  -> eventsDryRun.increment();
        }
    }
    public void recordStuckRecovered()       { stuckRecovered.increment(); }
}
