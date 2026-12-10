-- Stage 2: quorum-corroborated creator observations from client fingerprints.
--
-- Works absent from MangaDex/MangaUpdates still carry author names on the source that lists them.
-- Like `work_genre_observation`, individual accounts' claims stay private, delete with the account,
-- and are promoted into `work_creator` only once enough established accounts independently agree.

CREATE TABLE work_creator_observation (
    work_id     BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    creator_key TEXT        NOT NULL,
    user_id     TEXT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, creator_key, user_id)
);

CREATE INDEX work_creator_observation_user_idx
    ON work_creator_observation (user_id, work_id, creator_key);
