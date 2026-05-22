-- V99: DB-backed replay policy registry
-- Overrides the static POLICY_MAP in ReplaySafetyService for registered event types.
-- Absent event types fall back to the static map, then to ALLOW.
CREATE TABLE event_replay_policies (
    id              BIGSERIAL    PRIMARY KEY,
    event_type      VARCHAR(64)  NOT NULL,
    policy          VARCHAR(32)  NOT NULL,  -- ALLOW | BLOCKED | IDEMPOTENT_ONLY
    reason          VARCHAR(255),
    created_by      VARCHAR(128),
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_replay_policy_event_type UNIQUE (event_type),
    CONSTRAINT ck_replay_policy CHECK (policy IN ('ALLOW', 'BLOCKED', 'IDEMPOTENT_ONLY'))
);

CREATE INDEX IF NOT EXISTS idx_erp_event_type ON event_replay_policies (event_type);

-- Seed the existing static policy map as DB rows so the registry is populated on first boot
INSERT INTO event_replay_policies (event_type, policy, reason, created_by) VALUES
    ('REFUND_ISSUED',          'BLOCKED',        'External side effects — money movement', 'system'),
    ('PAYMENT_SUCCEEDED',      'IDEMPOTENT_ONLY','Duplicate charge risk',                  'system'),
    ('INVOICE_CREATED',        'IDEMPOTENT_ONLY','Duplicate invoice risk',                 'system'),
    ('PAYMENT_INTENT_CREATED', 'IDEMPOTENT_ONLY','Idempotency key already used',           'system'),
    ('SUBSCRIPTION_ACTIVATED', 'ALLOW',          'Idempotent activation',                  'system'),
    ('SUBSCRIPTION_CREATED',   'ALLOW',          'Idempotent creation',                    'system'),
    ('SUBSCRIPTION_CANCELLED', 'ALLOW',          'Idempotent cancellation',                'system'),
    ('PAYMENT_ATTEMPT_FAILED', 'ALLOW',          'No external side effects',               'system')
ON CONFLICT (event_type) DO NOTHING;
