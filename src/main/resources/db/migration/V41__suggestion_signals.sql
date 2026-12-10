-- Richer item-to-item suggestion signals:
--   1. `work_coread_neighbor`: directional top-K Shrunk IUF-RP3beta co-reading neighbours,
--      pre-ranked during the daily CoReading rebuild so blockbuster raw-count truncation never
--      drops true niche neighbours. Holds no account column and enforces the same >= 10 floor.
--   2. `work_tag`: curated granular trope/theme tags with weights (MangaUpdates categories,
--      MangaDex theme/format/content tags, and optional AniList ranked tags).
--   3. `work_creator`: normalized author/artist keys for same-creator discovery and de-crowding.
--   4. `work_publication`: magazine/serialization keys for editorial-cluster signals.
--   5. `work_relation_to_idx`: reverse lookup on existing `work_relation` table.

CREATE TABLE work_coread_neighbor (
    work_id       BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    other_work_id BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    readers       INTEGER     NOT NULL CHECK (readers > 0),
    score         REAL        NOT NULL CHECK (score > 0),
    refreshed_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, other_work_id),
    CHECK (work_id <> other_work_id)
);

CREATE INDEX work_coread_neighbor_rank_idx
    ON work_coread_neighbor (work_id, score DESC, other_work_id);

CREATE TABLE work_tag (
    work_id    BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    tag        TEXT        NOT NULL,
    weight     REAL        NOT NULL CHECK (weight > 0),
    origin     TEXT        NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, tag)
);

CREATE INDEX work_tag_tag_idx ON work_tag (tag);
CREATE INDEX work_tag_work_weight_idx ON work_tag (work_id, weight DESC, tag);

CREATE TABLE work_creator (
    work_id     BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    creator_key TEXT        NOT NULL,
    role        TEXT        NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, creator_key, role)
);

CREATE INDEX work_creator_key_idx ON work_creator (creator_key, work_id);

CREATE TABLE work_publication (
    work_id         BIGINT      NOT NULL REFERENCES work (id) ON DELETE CASCADE,
    publication_key TEXT        NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, publication_key)
);

CREATE INDEX work_publication_key_idx ON work_publication (publication_key, work_id);

CREATE INDEX IF NOT EXISTS work_relation_to_idx ON work_relation (to_work);

-- Backfill markers for gradual collection on already-enriched works without bursting upstream APIs.
ALTER TABLE work_enrichment ADD COLUMN signals_rechecked_at TIMESTAMPTZ;
ALTER TABLE work_enrichment ADD COLUMN anilist_checked_at TIMESTAMPTZ;
