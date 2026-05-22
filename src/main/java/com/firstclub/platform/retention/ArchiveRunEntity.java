package com.firstclub.platform.retention;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Persistence record for a single table-archival run.
 *
 * <p>Stored in {@code archival_runs} (created by V83 migration).  Each row
 * represents one execution of {@link ArchiveService} for a specific table.
 * Allows ops to query run history and detect stuck RUNNING runs.
 */
@Entity
@Table(name = "archival_runs")
@Getter
@Setter
@NoArgsConstructor
public class ArchiveRunEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "table_name", nullable = false, length = 128)
    private String tableName;

    @Column(name = "run_state", nullable = false, length = 16)
    private String runState;

    @Column(name = "rows_deleted", nullable = false)
    private int rowsDeleted;

    @Column(name = "cutoff_date", nullable = false)
    private LocalDateTime cutoffDate;

    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "error_message")
    private String errorMessage;

    public static ArchiveRunEntity startRun(String tableName, LocalDateTime cutoff) {
        ArchiveRunEntity e = new ArchiveRunEntity();
        e.tableName  = tableName;
        e.runState   = "RUNNING";
        e.rowsDeleted = 0;
        e.cutoffDate = cutoff;
        e.startedAt  = LocalDateTime.now();
        return e;
    }

    public void complete(int deleted) {
        this.rowsDeleted  = deleted;
        this.runState     = "COMPLETED";
        this.completedAt  = LocalDateTime.now();
    }

    public void fail(String message) {
        this.runState     = "FAILED";
        this.errorMessage = message;
        this.completedAt  = LocalDateTime.now();
    }
}
