-- Cross-title recommendations reported by external catalogues (initially MangaUpdates's user
-- `recommendations` and tag-based `category_recommendations`).
--
-- Stored by target (provider, external_id) rather than only by resolved target work_id so that
-- recommendations collected before the recommended series has been enriched resolve automatically
-- via `work_external_id` as soon as either work is described.
CREATE TABLE work_catalogue_recommendation (
    work_id            BIGINT      NOT NULL REFERENCES work(id) ON DELETE CASCADE,
    target_provider    TEXT        NOT NULL,
    target_external_id TEXT        NOT NULL,
    kind               TEXT        NOT NULL CHECK (kind IN ('user', 'category')),
    weight             INTEGER     NOT NULL CHECK (weight > 0),
    updated_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (work_id, target_provider, target_external_id, kind)
);

CREATE INDEX work_catalogue_recommendation_target_idx
    ON work_catalogue_recommendation (target_provider, target_external_id);

-- Marks works whose catalogue answer was read with recommendations kept, so previously enriched
-- works can be reopened once (most-read first) to collect their MangaUpdates recommendations.
ALTER TABLE work_enrichment ADD COLUMN recs_rechecked_at TIMESTAMPTZ;
