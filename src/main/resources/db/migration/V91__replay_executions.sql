-- V91: Replay execution tracking table
-- Tracks paginated, resumable replay operations with cursor checkpointing.

CREATE TABLE replay_executions (
    id              BIGSERIAL    PRIMARY KEY,
    execution_ref   VARCHAR(64)  NOT NULL UNIQUE,
    status          VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
    from_event_id   BIGINT       NOT NULL,
    to_event_id     BIGINT       NOT NULL,
    event_type      VARCHAR(64),
    merchant_id     BIGINT,
    last_cursor     BIGINT,
    total_candidate INT          NOT NULL DEFAULT 0,
    total_replayed  INT          NOT NULL DEFAULT 0,
    total_blocked   INT          NOT NULL DEFAULT 0,
    total_failed    INT          NOT NULL DEFAULT 0,
    dry_run         BOOLEAN      NOT NULL DEFAULT false,
    started_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMP,
    error_message   TEXT,
    initiated_by    VARCHAR(128),
    CONSTRAINT ck_replay_exec_status CHECK (status IN ('PENDING','RUNNING','PAUSED','DONE','FAILED','CANCELLED'))
);

CREATE INDEX IF NOT EXISTS idx_re_status     ON replay_executions (status);
CREATE INDEX IF NOT EXISTS idx_re_started_at ON replay_executions (started_at DESC);
