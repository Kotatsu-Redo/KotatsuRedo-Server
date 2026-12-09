-- Covering indexes on `work_alias_observation` for the hot similar-works reads.
--
-- `work_alias_observation_work_idx` (work_id, source) lets Postgres find a work's rows, but every
-- `readersOf` and `sourcesForAll` call still had to fetch tens of thousands of random heap pages
-- per request to read `user_id`, `source_key`, and `updated_at`. Once the table grew past RAM,
-- those heap fetches saturated disk I/O and the connection pool.
--
-- Using IF NOT EXISTS so instances that built these indexes CONCURRENTLY during an incident apply
-- this migration cleanly without rebuilding them under a write lock.
CREATE INDEX IF NOT EXISTS work_alias_observation_work_user_idx
    ON work_alias_observation (work_id, user_id);

CREATE INDEX IF NOT EXISTS work_alias_observation_work_sources_idx
    ON work_alias_observation (work_id, source, user_id)
    INCLUDE (source_key, updated_at);

-- Keep the visibility map fresh enough that index-only scans do not drift back to heap fetches
-- between the default 20% insert-vacuum intervals.
ALTER TABLE work_alias_observation SET (
    autovacuum_vacuum_insert_scale_factor = 0.02,
    autovacuum_vacuum_insert_threshold = 20000
);
