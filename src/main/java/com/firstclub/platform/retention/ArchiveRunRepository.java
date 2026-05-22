package com.firstclub.platform.retention;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface ArchiveRunRepository extends JpaRepository<ArchiveRunEntity, Long> {

    @Query("SELECT e FROM ArchiveRunEntity e WHERE e.tableName = :tableName ORDER BY e.startedAt DESC")
    List<ArchiveRunEntity> findByTableNameOrderByStartedAtDesc(String tableName);

    @Query("SELECT e FROM ArchiveRunEntity e WHERE e.runState = 'RUNNING' ORDER BY e.startedAt ASC")
    List<ArchiveRunEntity> findStuckRuns();
}
