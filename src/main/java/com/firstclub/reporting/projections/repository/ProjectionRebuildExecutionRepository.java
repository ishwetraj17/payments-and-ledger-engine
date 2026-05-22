package com.firstclub.reporting.projections.repository;

import com.firstclub.reporting.projections.entity.ProjectionRebuildExecution;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * Repository for {@link ProjectionRebuildExecution} records.
 *
 * <p>Supports status-based lookups for concurrency guard checks and
 * ordered history queries for the admin API.
 */
public interface ProjectionRebuildExecutionRepository
        extends JpaRepository<ProjectionRebuildExecution, Long> {

    /**
     * Returns the most recent execution for {@code projectionName} with the given
     * {@code status} (e.g. "BUILDING"), used to guard against concurrent rebuilds.
     */
    Optional<ProjectionRebuildExecution> findFirstByProjectionNameAndStatusOrderByStartedAtDesc(
            String projectionName, String status);

    /**
     * Returns all executions for {@code projectionName}, newest first.
     * Used by the admin status-listing endpoint.
     */
    List<ProjectionRebuildExecution> findByProjectionNameOrderByStartedAtDesc(
            String projectionName);
}
