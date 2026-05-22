package com.firstclub.dunning.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "dunning_attempts", indexes = {
        @Index(name = "idx_dunning_subscription", columnList = "subscription_id"),
        @Index(name = "idx_dunning_due",          columnList = "scheduled_at, status")
})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class DunningAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    /** Plain FK — not a JPA association to keep the entity self-contained. */
    @Column(name = "subscription_id", nullable = false)
    private Long subscriptionId;

    @Column(name = "invoice_id", nullable = false)
    private Long invoiceId;

    @Column(name = "attempt_number", nullable = false)
    private Integer attemptNumber;

    @Column(name = "scheduled_at", nullable = false)
    private LocalDateTime scheduledAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private DunningStatus status;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    // ── v2 policy-driven fields (null for legacy v1 attempts) ─────────────────

    /** FK to dunning_policies; null for v1 (pre-policy) attempts. */
    @Column(name = "dunning_policy_id")
    private Long dunningPolicyId;

    /** Payment method ID used for this attempt; null for legacy v1 attempts. */
    @Column(name = "payment_method_id")
    private Long paymentMethodId;

    /** True if this attempt used the backup payment method. */
    @Builder.Default
    @Column(name = "used_backup_method", nullable = false)
    private boolean usedBackupMethod = false;

    // ── Phase 16 — failure-code intelligence fields ───────────────────────────

    /**
     * ID of the PaymentIntent created in Phase A.  Persisted before the gateway call so
     * that a crash between Phase A commit and Phase C can be recovered without creating a
     * duplicate PI on the next processing cycle.
     */
    @Column(name = "pi_id")
    private Long piId;

    /** Raw failure code returned by the payment gateway (e.g. {@code "insufficient_funds"}). */
    @Column(name = "failure_code", length = 80)
    private String failureCode;

    /** Broad category derived from {@code failureCode} by {@code FailureCodeClassifier}. */
    @Column(name = "failure_category", length = 40)
    private String failureCategory;

    /** Decision taken by the strategy engine after classifying the failure. */
    @Column(name = "decision_taken", length = 30)
    private String decisionTaken;

    /** Human-readable explanation of the decision (stored for ops visibility). */
    @Column(name = "decision_reason", columnDefinition = "TEXT")
    private String decisionReason;

    /**
     * {@code true} when a non-retryable failure code caused this attempt to terminate
     * the entire dunning queue (stopped before the natural policy exhaustion point).
     */
    @Builder.Default
    @Column(name = "stopped_early", nullable = false)
    private boolean stoppedEarly = false;

    /**
     * Lease expiry set when an attempt transitions to {@code IN_PROGRESS}.
     *
     * <p>The recovery service treats any IN_PROGRESS attempt whose lease has expired
     * as belonging to a dead node and re-queues it to {@code SCHEDULED}.
     * A live node refreshes the lease via Phase A so the expiry is always in the future
     * for actively processed attempts.
     *
     * <p>Null for attempts created before P4 is deployed and for non-IN_PROGRESS states.
     */
    @Column(name = "lease_expires_at")
    private LocalDateTime leaseExpiresAt;

    /**
     * Number of times this attempt has been retried by the scheduler (P5).
     *
     * <p>Incremented in Phase A each time the crash-recovery path (IN_PROGRESS + piId)
     * is re-entered.  The retry budget engine uses this to enforce the per-attempt cap
     * ({@code MAX_RETRIES_PER_ATTEMPT = 3}) and dead-letter the attempt if exceeded.
     */
    @Builder.Default
    @Column(name = "retry_count", nullable = false)
    private int retryCount = 0;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public enum DunningStatus {
        SCHEDULED,
        /** Claimed by a scheduler run; resolves to SUCCESS or FAILED in Phase C. */
        IN_PROGRESS,
        SUCCESS,
        FAILED
    }
}
