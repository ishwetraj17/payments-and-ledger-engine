-- V94: Feature flags table for operational kill-switch support
--
-- Provides a DB-backed kill-switch mechanism for risky features introduced in
-- Phase 4. Each flag has:
--   name        — unique identifier used in code (e.g. "outbox.backpressure.enabled")
--   enabled     — current on/off state
--   description — human-readable purpose
--   updated_by  — last operator to toggle the flag
--
-- Flags are loaded at startup and cached with a configurable refresh interval
-- (default 60s). Operators can toggle flags without a code deploy.
--
-- NOTE: This migration was applied out-of-order (V94 after V99 was already
-- applied on some deployments). Requires spring.flyway.out-of-order=true.

CREATE TABLE IF NOT EXISTS feature_flags (
    name        VARCHAR(128) PRIMARY KEY,
    enabled     BOOLEAN      NOT NULL DEFAULT TRUE,
    description TEXT,
    updated_by  VARCHAR(128),
    updated_at  TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- Seed default Phase 4 feature flags
INSERT INTO feature_flags (name, enabled, description, updated_by) VALUES
    ('outbox.backpressure.enabled',         true,  'HTTP 503 shedding when outbox is at CRITICAL pressure level', 'system'),
    ('outbox.delivery.dual.enabled',        false, 'Enable dual-delivery (polling + Kafka) for outbox events',   'system'),
    ('projection.rebuild.shadow.enabled',   true,  'Use shadow-table swap for zero-downtime projection rebuilds','system'),
    ('replay.concurrency.cap.enabled',      true,  'Enforce MAX_CONCURRENT_REPLAYS cap on tracked replays',     'system'),
    ('replica.lag.hysteresis.enabled',      true,  'Require N consecutive safe readings before restoring replica routing', 'system'),
    ('dlq.age.alerts.enabled',              true,  'Fire Prometheus alerts when oldest DLQ entry age exceeds 24h', 'system'),
    ('saga.execution.logging.enabled',      true,  'Persist saga/step lifecycle events to saga_executions table', 'system')
ON CONFLICT (name) DO NOTHING;

CREATE INDEX IF NOT EXISTS idx_feature_flags_enabled ON feature_flags (enabled);
