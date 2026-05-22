package com.firstclub.events.replay.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Persistent record of a paginated, cursor-resumable event replay operation.
 *
 * <p>Created when {@link com.firstclub.events.replay.EventReplayService#replayWithTracking}
 * is called and updated incrementally as pages are processed.  The {@code lastCursor}
 * field holds the last successfully replayed event ID, enabling safe resume after failure.
 *
 * <p>Status lifecycle: PENDING → RUNNING → DONE (or FAILED or CANCELLED).
 * PAUSED is reserved for future operator-pause capability.
 *
 * <p>Status is stored as VARCHAR so new values can be added without a code deploy.
 */
@Entity
@Table(
    name = "replay_executions",
    indexes = {
        @Index(name = "idx_re_status",     columnList = "status"),
        @Index(name = "idx_re_started_at", columnList = "started_at")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class ReplayExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Stable idempotency key — callers supply a UUID to enable safe retries. */
    @Column(name = "execution_ref", nullable = false, unique = true, length = 64)
    private String executionRef;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    /** Inclusive lower bound of the event ID range being replayed. */
    @Column(name = "from_event_id", nullable = false)
    private Long fromEventId;

    /** Inclusive upper bound of the event ID range being replayed. */
    @Column(name = "to_event_id", nullable = false)
    private Long toEventId;

    /**
     * Optional event-type filter.  {@code null} means all event types are included.
     */
    @Column(name = "event_type", length = 64)
    private String eventType;

    /**
     * Optional merchant-scope filter.  {@code null} means all merchants are included.
     */
    @Column(name = "merchant_id")
    private Long merchantId;

    /**
     * Last successfully processed event ID.  Updated every checkpoint interval
     * (every 50 events) in a REQUIRES_NEW transaction so progress survives failures.
     */
    @Column(name = "last_cursor")
    private Long lastCursor;

    /** Total events matching the range + filter criteria. */
    @Builder.Default
    @Column(name = "total_candidate", nullable = false)
    private int totalCandidate = 0;

    /** Events successfully replayed (new replay event row created). */
    @Builder.Default
    @Column(name = "total_replayed", nullable = false)
    private int totalReplayed = 0;

    /** Events skipped by safety check (BLOCKED policy, already replayed, etc.). */
    @Builder.Default
    @Column(name = "total_blocked", nullable = false)
    private int totalBlocked = 0;

    /** Events where the replay call threw an unexpected exception. */
    @Builder.Default
    @Column(name = "total_failed", nullable = false)
    private int totalFailed = 0;

    /**
     * When {@code true}, safety checks run but no new event rows are persisted.
     * Counts are still tracked for dry-run reporting.
     */
    @Builder.Default
    @Column(name = "dry_run", nullable = false)
    private boolean dryRun = false;

    @CreationTimestamp
    @Column(name = "started_at", nullable = false, updatable = false)
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    /** Identity of the operator or system that triggered the replay. */
    @Column(name = "initiated_by", length = 128)
    private String initiatedBy;
}
