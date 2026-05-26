package com.firstclub.events.replay.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Per-event audit record for a tracked replay operation.
 *
 * <p>Written in batches during {@code EventReplayService.replayWithTracking()}.
 * Every candidate event gets one row regardless of outcome (REPLAYED, BLOCKED,
 * FAILED, or DRY_RUN), giving operators a complete event-level audit trail.
 *
 * <p>This table complements {@link ReplayExecution} (bulk-level counters) with
 * the per-event detail needed to answer "was event X replayed, and why?"
 *
 * <p>Outcome values match the CHECK constraint in V95.
 */
@Entity
@Table(
    name = "replay_audit_log",
    indexes = {
        @Index(name = "idx_replay_audit_execution_id",      columnList = "execution_id"),
        @Index(name = "idx_replay_audit_original_event_id", columnList = "original_event_id")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReplayAuditLogEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** FK to replay_executions — cascade-deletes with the parent execution. */
    @Column(name = "execution_id", nullable = false)
    private Long executionId;

    @Column(name = "original_event_id", nullable = false)
    private Long originalEventId;

    @Column(name = "event_type", length = 128)
    private String eventType;

    @Column(name = "merchant_id")
    private Long merchantId;

    /** REPLAYED, BLOCKED, FAILED, or DRY_RUN. */
    @Column(name = "outcome", nullable = false, length = 16)
    private String outcome;

    /** Populated for BLOCKED outcomes; contains the ReplaySafetyService reason. */
    @Column(name = "skip_reason", columnDefinition = "TEXT")
    private String skipReason;

    /** Populated for FAILED outcomes; truncated to 2000 chars before write. */
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}
