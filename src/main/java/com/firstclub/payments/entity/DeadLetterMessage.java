package com.firstclub.payments.entity;

import com.firstclub.payments.dlq.DlqFailureClass;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

@Entity
@Table(name = "dead_letter_messages")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class DeadLetterMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Origin of the failing message, e.g. "WEBHOOK". */
    @Column(nullable = false, length = 32)
    private String source;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String error;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /**
     * Coarse failure category copied from the outbox event at DLQ write time.
     * Matches {@code OutboxEvent.failureCategory} values.
     */
    @Column(name = "failure_category", length = 64)
    private String failureCategory;

    /**
     * Merchant ID copied from the outbox event — enables per-merchant DLQ filtering
     * without parsing the pipe-delimited payload.
     */
    @Column(name = "merchant_id")
    private Long merchantId;

    /**
     * Coarse failure classification assigned by {@link com.firstclub.payments.dlq.PoisonMessageClassifier}
     * at DLQ write time.  Stored as VARCHAR to survive enum evolution.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_class", length = 32)
    @Builder.Default
    private DlqFailureClass failureClass = DlqFailureClass.UNKNOWN;

    /**
     * When the entry was last reclassified by an operator or automated process.
     * Null on first write.
     */
    @Column(name = "reclassified_at")
    private LocalDateTime reclassifiedAt;

    /**
     * Number of retry attempts made after the entry landed in the DLQ.
     * Incremented each time the entry is re-queued via {@code DlqOpsService.retryDlqEntry}.
     */
    @Builder.Default
    @Column(name = "retry_count", nullable = false)
    private int retryCount = 0;
}
