-- Tracks duplicate-sweep runs so a sweep that crashed (e.g. OOM or SIGKILL before finishing)
-- is not automatically re-triggered on restart in a crash loop.
--
-- A normal run inserts a 'running' row before doing work and updates it to 'completed' or 'failed'
-- on exit. If the JVM dies mid-sweep, the latest row remains 'running' with finished_at IS NULL,
-- and the next scheduled sweep skips itself until an operator investigates and clears or marks it.
CREATE TABLE dedupe_sweep_run (
    id               BIGSERIAL   PRIMARY KEY,
    started_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at      TIMESTAMPTZ,
    status           TEXT        NOT NULL CHECK (status IN ('running', 'completed', 'failed', 'acknowledged')),
    candidates       INTEGER,
    planned          INTEGER,
    merged           INTEGER,
    undone           INTEGER,
    reindexed_titles INTEGER,
    error            TEXT
);

CREATE INDEX dedupe_sweep_run_started_idx ON dedupe_sweep_run (started_at DESC);
