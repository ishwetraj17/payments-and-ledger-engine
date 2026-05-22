package com.firstclub.events.replay.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Persistent override for a per-event-type replay policy.
 * Rows in this table take precedence over the static {@code POLICY_MAP} in
 * {@link com.firstclub.events.replay.ReplaySafetyService}.
 */
@Entity
@Table(name = "event_replay_policies", indexes = {
        @Index(name = "idx_erp_event_type", columnList = "event_type")
})
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class EventReplayPolicy {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_type", nullable = false, length = 64, unique = true)
    private String eventType;

    /** Stored as enum name string: ALLOW, BLOCKED, or IDEMPOTENT_ONLY. */
    @Column(name = "policy", nullable = false, length = 32)
    private String policy;

    @Column(name = "reason", length = 255)
    private String reason;

    @Column(name = "created_by", length = 128)
    private String createdBy;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onPersist() {
        if (updatedAt == null) {
            updatedAt = LocalDateTime.now();
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
