package com.firstclub.platform.datasource.topology;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Spring Data repository for {@link TopologyEventLog}.
 */
@Repository
public interface TopologyEventLogRepository extends JpaRepository<TopologyEventLog, Long> {

    /**
     * Returns all unacknowledged topology events, newest first.
     * Used by the ops controller to surface pending events for operator review.
     */
    List<TopologyEventLog> findByAcknowledgedFalseOrderByDetectedAtDesc();

    /**
     * Returns topology events of a specific type, newest first, with pagination.
     *
     * @param eventType the {@link TopologyEventType} name (e.g. "REPLICA_LAG_EXCEEDED")
     * @param pageable  pagination parameters
     */
    List<TopologyEventLog> findByEventTypeOrderByDetectedAtDesc(String eventType, Pageable pageable);
}
