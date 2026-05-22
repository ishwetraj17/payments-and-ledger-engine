package com.firstclub.platform.scheduler;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Central Micrometer instrumentation for all scheduled jobs.
 *
 * <p>Records per-scheduler metrics:
 * <ul>
 *   <li>{@code scheduler.run.total{job,outcome}} — total executions, tagged
 *       with {@code outcome=completed|skipped|failed}.</li>
 *   <li>{@code scheduler.run.duration{job}} — histogram of wall-clock
 *       execution time for completed runs.</li>
 *   <li>{@code scheduler.lock.skipped.total{job}} — incremented when
 *       advisory lock acquisition fails (another pod is running).</li>
 * </ul>
 *
 * <h3>Usage</h3>
 * <pre>
 *   schedulerMetrics.run("dunning-renewal", () -> {
 *       if (!guard.canRun()) return;
 *       doWork();
 *   });
 * </pre>
 */
@Component
@RequiredArgsConstructor
public class SchedulerMetrics {

    private final MeterRegistry meterRegistry;

    private final ConcurrentMap<String, Timer>   timers    = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> completed = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> skipped   = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Counter> failed    = new ConcurrentHashMap<>();

    /**
     * Wraps {@code task} with duration timing and outcome tracking.
     *
     * @param jobName scheduler name used as metric tag
     * @param task    the scheduler body; must not throw (catch internally)
     */
    public void run(String jobName, Runnable task) {
        long start = System.currentTimeMillis();
        try {
            task.run();
            completed(jobName).increment();
            timer(jobName).record(Duration.ofMillis(System.currentTimeMillis() - start));
        } catch (Exception e) {
            failed(jobName).increment();
            throw e;
        }
    }

    /** Records a skipped execution (lock not acquired / not primary). */
    public void recordSkip(String jobName) {
        skipped(jobName).increment();
    }

    /** Records a failed execution. */
    public void recordFailure(String jobName) {
        failed(jobName).increment();
    }

    // ── lazy metric registration ─────────────────────────────────────────────

    private Timer timer(String job) {
        return timers.computeIfAbsent(job, j ->
                Timer.builder("scheduler.run.duration")
                        .tag("job", j)
                        .description("Wall-clock duration of a scheduler run")
                        .register(meterRegistry));
    }

    private Counter completed(String job) {
        return completed.computeIfAbsent(job, j ->
                Counter.builder("scheduler.run.total")
                        .tag("job", j).tag("outcome", "completed")
                        .register(meterRegistry));
    }

    private Counter skipped(String job) {
        return skipped.computeIfAbsent(job, j ->
                Counter.builder("scheduler.run.total")
                        .tag("job", j).tag("outcome", "skipped")
                        .register(meterRegistry));
    }

    private Counter failed(String job) {
        return failed.computeIfAbsent(job, j ->
                Counter.builder("scheduler.run.total")
                        .tag("job", j).tag("outcome", "failed")
                        .register(meterRegistry));
    }
}
