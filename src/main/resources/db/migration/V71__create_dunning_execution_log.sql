-- Exactly-once execution log for V1 dunning gateway calls.
-- A row is written BEFORE the gateway call (state = INITIATED) and updated
-- to SUCCESS or FAILED when Phase C completes.  The unique constraint on
-- idempotency_key prevents duplicate INITIATED rows under concurrent schedulers.
CREATE TABLE dunning_execution_log (
    id              BIGSERIAL    PRIMARY KEY,
    attempt_id      BIGINT       NOT NULL,
    pi_id           BIGINT       NOT NULL,
    idempotency_key VARCHAR(120) NOT NULL,
    state           VARCHAR(16)  NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_dunning_exec_log_key UNIQUE (idempotency_key)
);

CREATE INDEX idx_dunning_exec_log_attempt ON dunning_execution_log (attempt_id);
