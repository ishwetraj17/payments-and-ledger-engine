-- =============================================================================
-- V96: Saga Execution Log
-- =============================================================================
-- Provides a lightweight, non-invasive audit trail for multi-step saga
-- execution.  Each saga type/ref pair has exactly one execution record
-- (enforced by the unique index on saga_type + saga_ref).  Steps are
-- recorded in the child table, keyed by saga_id + step_name.
--
-- Integration: SagaExecutionLogger writes to these tables using
-- Propagation.REQUIRES_NEW so that logging never rolls back the business
-- transaction.
-- =============================================================================

CREATE TABLE saga_executions (
    id              BIGSERIAL    PRIMARY KEY,
    saga_type       VARCHAR(64)  NOT NULL,   -- e.g. "PAYMENT_INTENT_CREATION"
    saga_ref        VARCHAR(128) NOT NULL,   -- business key, e.g. paymentIntentId
    status          VARCHAR(16)  NOT NULL DEFAULT 'STARTED',
    started_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMP,
    correlation_id  VARCHAR(128),
    merchant_id     BIGINT,
    error_message   TEXT,
    CONSTRAINT ck_saga_status CHECK (status IN ('STARTED','COMPLETED','FAILED','COMPENSATING','COMPENSATED'))
);

-- Uniqueness: one active saga per (type, ref) pair
CREATE UNIQUE INDEX IF NOT EXISTS idx_saga_type_ref
    ON saga_executions (saga_type, saga_ref);

CREATE INDEX IF NOT EXISTS idx_saga_status
    ON saga_executions (status);

CREATE INDEX IF NOT EXISTS idx_saga_started_at
    ON saga_executions (started_at DESC);

-- -----------------------------------------------------------------------------

CREATE TABLE saga_steps (
    id              BIGSERIAL    PRIMARY KEY,
    saga_id         BIGINT       NOT NULL REFERENCES saga_executions(id),
    step_name       VARCHAR(64)  NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'STARTED',
    started_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMP,
    error_message   TEXT,
    attempt_count   INT          NOT NULL DEFAULT 1,
    CONSTRAINT ck_saga_step_status CHECK (status IN ('STARTED','COMPLETED','FAILED','SKIPPED','COMPENSATED'))
);

CREATE INDEX IF NOT EXISTS idx_saga_steps_saga_id
    ON saga_steps (saga_id);
