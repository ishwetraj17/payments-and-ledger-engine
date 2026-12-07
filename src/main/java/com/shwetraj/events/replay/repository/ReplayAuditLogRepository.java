package com.shwetraj.events.replay.repository;

import com.shwetraj.events.replay.entity.ReplayAuditLogEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ReplayAuditLogRepository extends JpaRepository<ReplayAuditLogEntry, Long> {

    List<ReplayAuditLogEntry> findByExecutionIdOrderByCreatedAtAsc(Long executionId);

    List<ReplayAuditLogEntry> findByOriginalEventIdOrderByCreatedAtDesc(Long originalEventId);
}
