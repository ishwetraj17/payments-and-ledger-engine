-- V93: Projection rebuild execution tracking
-- Tracks shadow-table rebuild operations with cursor checkpointing and swap metadata.

CREATE TABLE projection_rebuild_executions (
    id              BIGSERIAL     PRIMARY KEY,
    projection_name VARCHAR(64)   NOT NULL,
    status          VARCHAR(16)   NOT NULL DEFAULT 'PENDING',
    started_at      TIMESTAMP     NOT NULL DEFAULT NOW(),
    completed_at    TIMESTAMP,
    last_cursor     BIGINT,
    rows_processed  INT           NOT NULL DEFAULT 0,
    error_message   TEXT,
    shadow_table    VARCHAR(128),
    CONSTRAINT ck_rebuild_status CHECK (status IN ('PENDING','BUILDING','SWAPPING','DONE','FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_rebuild_exec_name_status
    ON projection_rebuild_executions (projection_name, status);

CREATE INDEX IF NOT EXISTS idx_rebuild_exec_started_at
    ON projection_rebuild_executions (started_at DESC);
