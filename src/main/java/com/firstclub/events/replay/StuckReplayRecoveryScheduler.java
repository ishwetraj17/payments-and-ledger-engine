package com.firstclub.events.replay;

import com.firstclub.events.replay.entity.ReplayExecution;
import com.firstclub.events.replay.repository.ReplayExecutionRepository;
import com.firstclub.platform.datasource.WorkloadContext;
import com.firstclub.platform.datasource.WorkloadType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Detects and recovers replay executions permanently stuck in RUNNING state.
 *
 * <h3>Why this is needed</h3>
 * <p>{@link EventReplayService#replayWithTracking} runs with
 * {@code propagation=NOT_SUPPORTED} and drives a JVM-resident thread.  If the JVM
 * crashes or is OOM-killed mid-replay, the {@link ReplayExecution} row stays
 * permanently in {@code RUNNING} with no in-JVM cancellation flag — the concurrency
 * cap will block all subsequent replays indefinitely.
 *
 * <h3>Recovery heuristic</h3>
 * <p>Any execution in {@code RUNNING} state whose {@code started_at} is older than
 * {@code app.replay.stuck-threshold-hours} (default 4 h) is assumed to have been
 * abandoned.  It is force-transitioned to {@code FAILED} so the slot opens up and
 * operators are alerted via the {@code replay.stuck.recovered.total} metric.
 *
 * <h3>Idempotency</h3>
 * <p>The recovery is safe to re-run: already-FAILED rows are ignored; already-DONE
 * rows are ignored.  Re-running the same replay after recovery is safe because the
 * replay domain events are append-only and idempotency guards in downstream consumers
 * prevent double-processing.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class StuckReplayRecoveryScheduler {

    static final int DEFAULT_STUCK_THRESHOLD_HOURS = 4;

    @Value("${app.replay.stuck-threshold-hours:" + DEFAULT_STUCK_THRESHOLD_HOURS + "}")
    private int stuckThresholdHours;

    private final ReplayExecutionRepository executionRepository;

    /** Optional — null only in rare test configurations without full Phase 4 wiring. Package-private for test injection. */
    @Autowired(required = false)
    ReplayMetricsService replayMetricsService;

    /**
     * Runs every 30 minutes after a 5-minute startup delay.
     * Lightweight: one range-scan on replay_executions, typically returning 0 rows.
     */
    @Scheduled(fixedRate = 30 * 60_000, initialDelay = 5 * 60_000)
    @Transactional
    public void recoverStuckExecutions() {
        try (var ctx = WorkloadContext.with(WorkloadType.SCHEDULER)) {
            doRecover();
        }
    }

    void doRecover() {
        LocalDateTime threshold = LocalDateTime.now().minusHours(stuckThresholdHours);
        List<ReplayExecution> stuck = executionRepository.findByStatusAndStartedAtBefore("RUNNING", threshold);

        if (stuck.isEmpty()) {
            return;
        }

        log.warn("[REPLAY-RECOVERY] {} RUNNING execution(s) stuck for >{} h — force-failing",
                stuck.size(), stuckThresholdHours);

        for (ReplayExecution exec : stuck) {
            exec.setStatus("FAILED");
            exec.setCompletedAt(LocalDateTime.now());
            String msg = "Stuck execution recovered: was RUNNING for >" + stuckThresholdHours
                    + " hours with no in-JVM progress signal. Likely cause: JVM crash or OOM during replay."
                    + " Safe to re-run from lastCursor=" + exec.getLastCursor() + ".";
            exec.setErrorMessage(msg.substring(0, Math.min(msg.length(), 2000)));
            executionRepository.save(exec);

            if (replayMetricsService != null) {
                replayMetricsService.recordStuckRecovered();
            }
            log.warn("[REPLAY-RECOVERY] Force-failed executionId={} ref={} startedAt={}",
                    exec.getId(), exec.getExecutionRef(), exec.getStartedAt());
        }
    }
}
