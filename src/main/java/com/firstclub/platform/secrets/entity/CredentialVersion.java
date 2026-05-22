package com.firstclub.platform.secrets.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Tracks versioned credential material for dual-key rotation.
 *
 * <h3>Rotation lifecycle</h3>
 * <pre>
 *  NEXT ──► ACTIVE ──► RETIRED
 * </pre>
 *
 * <ul>
 *   <li>At most one ACTIVE and one NEXT version per {@code credentialName}.</li>
 *   <li>When a NEXT version is promoted, the existing ACTIVE is retired.</li>
 *   <li>RETIRED versions are kept for audit; hard-delete is a separate ops task.</li>
 * </ul>
 *
 * <h3>Key material</h3>
 * Stored as a plain UTF-8 string in this portfolio implementation.
 * In production this column would hold a KMS-encrypted ciphertext.
 */
@Entity
@Table(
    name = "credential_versions",
    indexes = {
        @Index(name = "idx_cv_name_status", columnList = "credential_name, status"),
        @Index(name = "idx_cv_name_version", columnList = "credential_name, version", unique = true)
    }
)
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(of = "id")
public class CredentialVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Logical name identifying what this credential protects (e.g. "webhook.secret", "jwt.key"). */
    @Column(name = "credential_name", nullable = false, length = 128)
    private String credentialName;

    /** Monotonically increasing version number per credential name. */
    @Column(nullable = false)
    private int version;

    /** Credential key material. In production this would be KMS-encrypted. */
    @Column(name = "key_material", nullable = false, columnDefinition = "TEXT")
    private String keyMaterial;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private CredentialStatus status;

    /** Free-text note for ops (e.g. "scheduled rotation", "emergency revoke"). */
    @Column(length = 512)
    private String notes;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "activated_at")
    private LocalDateTime activatedAt;

    @Column(name = "retired_at")
    private LocalDateTime retiredAt;

    public enum CredentialStatus {
        /** Ready to become active; used in dual-key overlap window. */
        NEXT,
        /** Currently in use for signing / verification. */
        ACTIVE,
        /** No longer used; retained for audit. */
        RETIRED
    }
}
