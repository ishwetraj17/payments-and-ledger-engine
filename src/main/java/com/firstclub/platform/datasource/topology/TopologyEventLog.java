package com.firstclub.platform.datasource.topology;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * JPA entity for the {@code topology_events} table (created in V98).
 *
 * <p>Records every observed topology state change — primary failovers, replica
 * additions/removals, and lag threshold crossings.  Rows are append-only and
 * are acknowledged via {@link TopologyOpsController}.
 */
@Entity
@Table(
    name = "topology_events",
    indexes = {
        @Index(name = "idx_te_detected_at",   columnList = "detected_at DESC"),
        @Index(name = "idx_te_acknowledged",  columnList = "acknowledged")
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class TopologyEventLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Type of topology change.  Stored as a {@code VARCHAR(32)} string to
     * avoid coupling the schema to the enum ordinal ordering.
     */
    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    /** JDBC URL of the primary at the time of the event. */
    @Column(name = "primary_url", length = 255)
    private String primaryUrl;

    /** JDBC URL of the replica at the time of the event (null when not applicable). */
    @Column(name = "replica_url", length = 255)
    private String replicaUrl;

    @CreationTimestamp
    @Column(name = "detected_at", nullable = false, updatable = false)
    private LocalDateTime detectedAt;

    /** Set to {@code true} by an operator via the admin API after review. */
    @Builder.Default
    @Column(name = "acknowledged", nullable = false)
    private boolean acknowledged = false;

    /** Free-text notes — e.g. lag value at time of detection. */
    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;
}
