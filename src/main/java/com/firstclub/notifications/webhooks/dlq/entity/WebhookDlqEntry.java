package com.firstclub.notifications.webhooks.dlq.entity;

import com.firstclub.payments.dlq.DlqFailureClass;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Dead-letter record for webhook deliveries that exhausted all retry attempts.
 *
 * <p>A row is written here by {@link com.firstclub.notifications.webhooks.dlq.scheduler.WebhookDlqPoller}
 * when it observes a {@code GAVE_UP} delivery.  The original delivery row is preserved
 * in {@code merchant_webhook_deliveries} — this table adds replay tracking on top.
 *
 * <h3>Lifecycle</h3>
 * <pre>
 *  QUEUED ──► REPLAYED  (replay re-enqueued a new delivery)
 *         └──► POISONED  (replayCount ≥ MAX_REPLAYS — operator must investigate)
 *         └──► RESOLVED  (manually cleared by operator)
 * </pre>
 *
 * <h3>Poison detection</h3>
 * An entry is POISONED when {@code replayCount ≥ MAX_REPLAYS}.  This prevents
 * an infinite replay loop for endpoints that are permanently broken.
 */
@Entity
@Table(
    name = "webhook_dlq_entries",
    indexes = {
        @Index(name = "idx_wdlq_status",      columnList = "status"),
        @Index(name = "idx_wdlq_merchant",    columnList = "merchant_id, status"),
        @Index(name = "idx_wdlq_delivery_id", columnList = "delivery_id", unique = true)
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class WebhookDlqEntry {

    /** Maximum number of times a DLQ entry may be replayed before it is POISONED. */
    public static final int MAX_REPLAYS = 3;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Reference to the originating delivery row (preserved, not deleted). */
    @Column(name = "delivery_id", nullable = false, unique = true)
    private Long deliveryId;

    @Column(name = "endpoint_id", nullable = false)
    private Long endpointId;

    @Column(name = "merchant_id")
    private Long merchantId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    /** Full JSON payload copied from the original delivery for replay. */
    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    private String payload;

    /** Pre-computed HMAC-SHA256 signature copied from the original delivery. */
    @Column(name = "signature", nullable = false, length = 255)
    private String signature;

    @Column(name = "failure_reason", columnDefinition = "TEXT")
    private String failureReason;

    @Column(name = "last_response_code")
    private Integer lastResponseCode;

    @Column(name = "original_attempt_count", nullable = false)
    private int originalAttemptCount;

    @Builder.Default
    @Column(name = "replay_count", nullable = false)
    private int replayCount = 0;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private WebhookDlqStatus status;

    /** Correlation ID from the original event for trace linkage. */
    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "last_replayed_at")
    private LocalDateTime lastReplayedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /**
     * Coarse failure classification assigned by
     * {@link com.firstclub.payments.dlq.PoisonMessageClassifier} at ingest time.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_class", length = 32)
    @Builder.Default
    private DlqFailureClass failureClass = DlqFailureClass.UNKNOWN;

    /**
     * When the entry was last reclassified by an operator or automated process.
     */
    @Column(name = "reclassified_at")
    private LocalDateTime reclassifiedAt;

    public enum WebhookDlqStatus {
        /** Awaiting operator review or scheduled replay. */
        QUEUED,
        /** Replay was requested — a new delivery was enqueued. */
        REPLAYED,
        /** replayCount reached MAX_REPLAYS — no further automatic retries. */
        POISONED,
        /** Manually resolved by an operator (out-of-band fix applied). */
        RESOLVED
    }
}
