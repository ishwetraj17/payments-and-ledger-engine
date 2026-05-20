package com.firstclub.dunning.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * Exactly-once execution log for V1 dunning gateway calls.
 *
 * <p>A row is written in a {@code REQUIRES_NEW} transaction <em>before</em> the
 * gateway call with state {@code INITIATED}.  The same transaction boundary (Phase C)
 * that updates the {@link DunningAttempt} also advances the state to {@code SUCCESS}
 * or {@code FAILED}.
 *
 * <p>The {@code idempotency_key} unique constraint prevents two scheduler pods from
 * persisting duplicate INITIATED rows for the same attempt, and the pre-Phase-B
 * check uses it to detect whether the gateway call was already attempted and either
 * skip or safely retry with the same key.
 */
@Entity
@Table(name = "dunning_execution_log", indexes = {
        @Index(name = "idx_dunning_exec_log_attempt", columnList = "attempt_id")
})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class DunningExecutionLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "attempt_id", nullable = false)
    private Long attemptId;

    @Column(name = "pi_id", nullable = false)
    private Long piId;

    /**
     * Deterministic key — format: {@code "dunning:v1:{attemptId}:{piId}"}.
     * Unique constraint guarantees at-most-one INITIATED row per charge attempt.
     */
    @Column(name = "idempotency_key", nullable = false, unique = true, length = 120)
    private String idempotencyKey;

    /**
     * Distributed trace correlation ID (UUID).  Generated in Phase A and persisted with
     * the INITIATED log entry.  Propagated through Phase B and Phase C so every log line
     * and metric tag for a single attempt can be correlated by this ID.
     *
     * <p>Null for rows created before P3 was deployed; non-null for all new rows.
     */
    @Column(name = "execution_id", length = 36)
    private String executionId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ExecutionState state;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public enum ExecutionState {
        /** Gateway call has been initiated; outcome not yet known. */
        INITIATED,
        SUCCESS,
        FAILED
    }
}
