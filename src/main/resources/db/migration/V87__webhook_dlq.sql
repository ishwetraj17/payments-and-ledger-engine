-- V87: Webhook dead-letter queue
-- Stores GAVE_UP deliveries for operator review, replay, and poison detection.

CREATE TABLE webhook_dlq_entries (
    id                     BIGSERIAL PRIMARY KEY,
    delivery_id            BIGINT       NOT NULL UNIQUE,
    endpoint_id            BIGINT       NOT NULL,
    merchant_id            BIGINT,
    event_type             VARCHAR(64)  NOT NULL,
    payload                TEXT         NOT NULL,
    signature              VARCHAR(255) NOT NULL,
    failure_reason         TEXT,
    last_response_code     INT,
    original_attempt_count INT          NOT NULL DEFAULT 0,
    replay_count           INT          NOT NULL DEFAULT 0,
    status                 VARCHAR(16)  NOT NULL DEFAULT 'QUEUED',
    correlation_id         VARCHAR(128),
    last_replayed_at       TIMESTAMP,
    created_at             TIMESTAMP    NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_wdlq_status CHECK (status IN ('QUEUED', 'REPLAYED', 'POISONED', 'RESOLVED'))
);

CREATE INDEX idx_wdlq_status      ON webhook_dlq_entries (status);
CREATE INDEX idx_wdlq_merchant    ON webhook_dlq_entries (merchant_id, status);
-- delivery_id unique constraint already creates an index
