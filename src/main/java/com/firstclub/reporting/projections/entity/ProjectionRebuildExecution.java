package com.firstclub.reporting.projections.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Persistent record of a single projection rebuild operation.
 *
 * <p>Created when a rebuild is requested and updated throughout the lifecycle:
 * PENDING → BUILDING → SWAPPING → DONE (or FAILED at any stage).
 *
 * <p>The {@code lastCursor} field enables resume semantics: if a rebuild is
 * interrupted, a new execution can start from the last committed cursor position
 * rather than from scratch.
 *
 * <p>Status values are intentionally stored as VARCHAR (not enum) so that new
 * statuses can be added via Flyway migration without code changes.
 */
@Entity
@Table(
    name = "projection_rebuild_executions",
    indexes = {
        @Index(name = "idx_rebuild_exec_name_status", columnList = "projection_name, status"),
        @Index(name = "idx_rebuild_exec_started_at",  columnList = "started_at")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class ProjectionRebuildExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "projection_name", nullable = false, length = 64)
    private String projectionName;

    /**
     * Coarse lifecycle state.  Valid values: PENDING, BUILDING, SWAPPING, DONE, FAILED.
     * Managed manually — not via a JPA lifecycle callback.
     */
    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @CreationTimestamp
    @Column(name = "started_at", nullable = false, updatable = false)
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    /**
     * Last successfully processed entity/event ID.  Updated every checkpoint interval
     * so that a failed rebuild can resume without reprocessing from zero.
     */
    @Column(name = "last_cursor")
    private Long lastCursor;

    @Builder.Default
    @Column(name = "rows_processed", nullable = false)
    private int rowsProcessed = 0;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    /**
     * Name of the shadow table being built (e.g. {@code customer_billing_summary_projection_shadow}).
     * Populated when the shadow table is created; null for legacy direct-write rebuilds.
     */
    @Column(name = "shadow_table", length = 128)
    private String shadowTable;

    /**
     * No-op PreUpdate callback — completedAt and status are managed by
     * {@link com.firstclub.reporting.projections.service.ProjectionRebuildCoordinator}.
     */
    @PreUpdate
    void updateCompletedAt() {
        // intentionally empty — lifecycle management is explicit
    }
}
