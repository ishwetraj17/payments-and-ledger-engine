package com.firstclub.events.replay.repository;

import com.firstclub.events.replay.entity.ReplayExecution;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Repository for {@link ReplayExecution} records.
 */
public interface ReplayExecutionRepository extends JpaRepository<ReplayExecution, Long> {

    /** Looks up an execution by its stable idempotency reference. */
    Optional<ReplayExecution> findByExecutionRef(String executionRef);

    /** Returns all executions with a given status, newest first. */
    List<ReplayExecution> findByStatusOrderByStartedAtDesc(String status);

    /** Returns the single most-recent execution with a given status. */
    Optional<ReplayExecution> findFirstByStatusOrderByStartedAtDesc(String status);

    /** Counts executions currently in the given status (used for concurrency cap). */
    long countByStatus(String status);

    /**
     * Finds RUNNING executions that started before {@code threshold} — used by the
     * stuck-replay recovery scheduler to detect orphaned JVM-crash survivors.
     */
    List<ReplayExecution> findByStatusAndStartedAtBefore(String status, LocalDateTime threshold);
}
