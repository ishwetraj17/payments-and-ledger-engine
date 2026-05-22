package com.firstclub.platform.saga.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * JPA entity for the {@code saga_steps} table (created in V96).
 *
 * <p>Records the execution status of individual steps within a
 * {@link SagaExecution}.  Each (saga_id, step_name) pair represents one step.
 *
 * <h3>Status lifecycle</h3>
 * <pre>
 *   STARTED ──► COMPLETED
 *           └──► FAILED
 *           └──► SKIPPED
 *           └──► COMPENSATED
 * </pre>
 */
@Entity
@Table(
    name = "saga_steps",
    indexes = {
        @Index(name = "idx_saga_steps_saga_id", columnList = "saga_id")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class SagaStep {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "saga_id", nullable = false)
    private SagaExecution saga;

    /** Step name constant, e.g. {@code "RESERVE_PAYMENT"}, {@code "PUBLISH_EVENT"}. */
    @Column(name = "step_name", nullable = false, length = 64)
    private String stepName;

    /** Current lifecycle status of this step. */
    @Column(name = "status", nullable = false, length = 16)
    @Builder.Default
    private String status = "STARTED";

    @Column(name = "started_at", nullable = false)
    @Builder.Default
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    /**
     * Number of times this step has been attempted.
     * Incremented by the saga runner each time the step is retried after failure.
     */
    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private int attemptCount = 1;
}
