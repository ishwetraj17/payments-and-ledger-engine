package com.firstclub.events.replay;

/**
 * Summary result returned by {@link EventReplayService#replayWithTracking}.
 *
 * @param executionId  primary key of the {@link com.firstclub.events.replay.entity.ReplayExecution} row
 * @param executionRef stable idempotency reference UUID
 * @param replayed     number of events successfully replayed
 * @param blocked      number of events skipped by safety checks
 * @param failed       number of events that caused unexpected errors
 * @param dryRun       whether this was a dry run (no rows written)
 */
public record ReplayExecutionResult(
        Long    executionId,
        String  executionRef,
        int     replayed,
        int     blocked,
        int     failed,
        boolean dryRun) {
}
