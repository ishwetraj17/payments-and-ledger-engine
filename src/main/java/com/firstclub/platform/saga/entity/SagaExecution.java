package com.firstclub.platform.saga.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * JPA entity for the {@code saga_executions} table (created in V96).
 *
 * <p>Represents a single execution of a named saga for a specific business
 * entity reference.  The unique constraint on (saga_type, saga_ref) ensures
 * that at most one active execution record exists per business entity.
 *
 * <h3>Status lifecycle</h3>
 * <pre>
 *   STARTED ──► COMPLETED
 *           └──► FAILED
 *           └──► COMPENSATING ──► COMPENSATED
 * </pre>
 */
@Entity
@Table(
    name = "saga_executions",
    indexes = {
        @Index(name = "idx_saga_status",     columnList = "status"),
        @Index(name = "idx_saga_started_at", columnList = "started_at DESC")
    },
    uniqueConstraints = {
        @UniqueConstraint(name = "idx_saga_type_ref", columnNames = {"saga_type", "saga_ref"})
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class SagaExecution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Saga type constant, e.g. {@code "PAYMENT_INTENT_CREATION"}. */
    @Column(name = "saga_type", nullable = false, length = 64)
    private String sagaType;

    /** Business-entity reference, e.g. the payment intent ID as a string. */
    @Column(name = "saga_ref", nullable = false, length = 128)
    private String sagaRef;

    /** Current lifecycle status of this saga execution. */
    @Column(name = "status", nullable = false, length = 16)
    @Builder.Default
    private String status = "STARTED";

    @Column(name = "started_at", nullable = false)
    @Builder.Default
    private LocalDateTime startedAt = LocalDateTime.now();

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "merchant_id")
    private Long merchantId;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;
}
