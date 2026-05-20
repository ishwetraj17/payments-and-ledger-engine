package com.firstclub.dunning.repository;

import com.firstclub.dunning.entity.DunningExecutionLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface DunningExecutionLogRepository extends JpaRepository<DunningExecutionLog, Long> {

    /** Primary deduplication lookup — idempotency_key is unique. */
    Optional<DunningExecutionLog> findByIdempotencyKey(String idempotencyKey);

    /** Audit / recovery: all log entries for a given attempt. */
    List<DunningExecutionLog> findByAttemptId(Long attemptId);

    /**
     * Recovery query: finds execution logs in {@code state} whose {@code updated_at}
     * is before {@code threshold}.
     *
     * <p>Primary use: find stale {@code INITIATED} rows that indicate a gateway call was
     * started but the process crashed before Phase C could record the outcome.
     */
    List<DunningExecutionLog> findByStateAndUpdatedAtBefore(
            DunningExecutionLog.ExecutionState state, LocalDateTime threshold);
}
