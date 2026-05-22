-- V89: Credential version table for dual-key rotation.
-- Supports prepare (NEXT) → promote (ACTIVE) → retire lifecycle.

CREATE TABLE credential_versions (
    id              BIGSERIAL    PRIMARY KEY,
    credential_name VARCHAR(128) NOT NULL,
    version         INT          NOT NULL,
    key_material    TEXT         NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'NEXT',
    notes           VARCHAR(512),
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    activated_at    TIMESTAMP,
    retired_at      TIMESTAMP,

    CONSTRAINT uq_cv_name_version   UNIQUE (credential_name, version),
    CONSTRAINT chk_cv_status        CHECK (status IN ('NEXT', 'ACTIVE', 'RETIRED'))
);

CREATE INDEX idx_cv_name_status ON credential_versions (credential_name, status);
