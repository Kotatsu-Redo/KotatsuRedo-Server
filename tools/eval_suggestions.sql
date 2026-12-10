-- Offline evaluation harness for co-reading & item-to-item suggestions.
--
-- Runs read-only inside a rolled-back transaction against a staging copy or dump of production
-- data (never run directly on a busy production primary during peak hours).
--
-- Protocol:
--   1. For every unsanctioned account with >= 5 distinct active works, split its works
--      chronologically: the oldest 80% form the training history, the newest 20% form the
--      held-out test set.
--   2. Compare the legacy raw-count cosine ranking against the upgraded Shrunk IUF-RP3beta
--      ranking on the exact same training split.
--   3. Report Recall@10, NDCG@10, Pass-Collision@10 (fraction of top-10 recommendations that
--      the user actually passed on in `work_pass`), Catalog Coverage, and Long-Tail Novelty.
--
-- Usage:
--   psql "$STAGING_DATABASE_URL" -f tools/eval_suggestions.sql

BEGIN;
SET LOCAL statement_timeout = '120s';

CREATE TEMP TABLE eval_events ON COMMIT DROP AS
SELECT o.user_id,
       o.work_id,
       max(o.updated_at) AS last_seen,
       coalesce(max(r.value), 0) AS rating_val,
       EXISTS (
           SELECT 1 FROM work_pass p
           WHERE p.user_id = o.user_id AND p.work_id = o.work_id
       ) AS passed
FROM work_alias_observation o
JOIN app_user u ON u.id = o.user_id
JOIN work w ON w.id = o.work_id AND w.merged_into IS NULL
LEFT JOIN rating r ON r.user_id = o.user_id AND r.work_id = o.work_id
WHERE NOT u.is_banned AND NOT u.is_shadowbanned
GROUP BY o.user_id, o.work_id;

CREATE TEMP TABLE eval_split ON COMMIT DROP AS
SELECT user_id,
       work_id,
       last_seen,
       rating_val,
       passed,
       row_number() OVER (PARTITION BY user_id ORDER BY last_seen ASC, work_id) AS seq,
       count(*) OVER (PARTITION BY user_id) AS total_works
FROM eval_events
WHERE NOT passed AND (rating_val = 0 OR rating_val > 4);

CREATE TEMP TABLE eval_train ON COMMIT DROP AS
SELECT user_id, work_id, last_seen, (rating_val >= 8) AS liked
FROM eval_split
WHERE total_works >= 5 AND seq <= floor(total_works * 0.8);

CREATE TEMP TABLE eval_test ON COMMIT DROP AS
SELECT user_id, work_id
FROM eval_split
WHERE total_works >= 5 AND seq > floor(total_works * 0.8);

-- Last training item per user serves as the seed work for single-seed item-to-item evaluation.
CREATE TEMP TABLE eval_seeds ON COMMIT DROP AS
SELECT DISTINCT ON (user_id) user_id, work_id AS seed_work
FROM eval_train
ORDER BY user_id, last_seen DESC, work_id DESC;

CREATE INDEX ON eval_train (user_id, work_id);
CREATE INDEX ON eval_test (user_id, work_id);
ANALYZE eval_train;

CREATE TEMP TABLE eval_user_w ON COMMIT DROP AS
SELECT user_id, 1.0 / power(count(*)::float8, 0.5) AS inv_deg
FROM eval_train
GROUP BY user_id;

CREATE TEMP TABLE eval_work_w ON COMMIT DROP AS
SELECT t.work_id,
       count(*)::float8 AS raw_deg,
       sum(u.inv_deg) AS iuf_deg
FROM eval_train t
JOIN eval_user_w u ON u.user_id = t.user_id
GROUP BY t.work_id;

CREATE TEMP TABLE eval_pairs ON COMMIT DROP AS
SELECT x.work_id AS work_a,
       y.work_id AS work_b,
       count(*)::int AS readers,
       sum(
           uw.inv_deg
           * (0.35 + 0.65 * exp(-abs(extract(epoch FROM (x.last_seen - y.last_seen))) / (90.0 * 86400.0)))
           * CASE WHEN x.liked AND y.liked THEN 1.5 ELSE 1.0 END
       ) AS weighted
FROM eval_train x
JOIN eval_train y ON y.user_id = x.user_id AND y.work_id > x.work_id
JOIN eval_user_w uw ON uw.user_id = x.user_id
GROUP BY x.work_id, y.work_id
HAVING count(*) >= 10;

-- Baseline: legacy top-50 by raw readers, ranked by unshrunk cosine.
CREATE TEMP TABLE eval_baseline_recs ON COMMIT DROP AS
WITH directed AS (
    SELECT work_a AS work_id, work_b AS other_id, readers FROM eval_pairs
    UNION ALL
    SELECT work_b AS work_id, work_a AS other_id, readers FROM eval_pairs
),
top_raw AS (
    SELECT work_id, other_id, readers,
           row_number() OVER (PARTITION BY work_id ORDER BY readers DESC, other_id) AS raw_rank
    FROM directed
),
scored AS (
    SELECT t.work_id,
           t.other_id,
           t.readers / sqrt(a.raw_deg * b.raw_deg) AS score,
           row_number() OVER (
               PARTITION BY t.work_id
               ORDER BY t.readers / sqrt(a.raw_deg * b.raw_deg) DESC, t.other_id
           ) AS rk
    FROM top_raw t
    JOIN eval_work_w a ON a.work_id = t.work_id
    JOIN eval_work_w b ON b.work_id = t.other_id
    WHERE t.raw_rank <= 50
)
SELECT work_id, other_id, rk FROM scored WHERE rk <= 10;

-- Upgraded: Shrunk IUF-RP3beta (alpha=0.5, beta=0.6, shrinkage=20, temporal + co-like weighting).
CREATE TEMP TABLE eval_rp3_recs ON COMMIT DROP AS
WITH directed AS (
    SELECT work_a AS work_id, work_b AS other_id, readers, weighted FROM eval_pairs
    UNION ALL
    SELECT work_b AS work_id, work_a AS other_id, readers, weighted FROM eval_pairs
),
scored AS (
    SELECT d.work_id,
           d.other_id,
           (d.readers::float8 / (d.readers::float8 + 20.0)) *
             least(1.0, d.weighted / NULLIF(power(a.iuf_deg, 0.4) * power(b.iuf_deg, 0.6), 0.0)) AS score
    FROM directed d
    JOIN eval_work_w a ON a.work_id = d.work_id
    JOIN eval_work_w b ON b.work_id = d.other_id
),
ranked AS (
    SELECT work_id, other_id,
           row_number() OVER (PARTITION BY work_id ORDER BY score DESC, other_id) AS rk
    FROM scored
)
SELECT work_id, other_id, rk FROM ranked WHERE rk <= 10;

WITH totals AS (
    SELECT greatest(count(DISTINCT user_id), 1)::float8 AS total_users FROM eval_train
),
models AS (
    SELECT 'legacy_raw_cosine' AS model, work_id, other_id, rk FROM eval_baseline_recs
    UNION ALL
    SELECT 'shrunk_iuf_rp3beta' AS model, work_id, other_id, rk FROM eval_rp3_recs
),
per_user AS (
    SELECT m.model,
           s.user_id,
           count(t.work_id)::float8 / greatest((SELECT count(*) FROM eval_test et WHERE et.user_id = s.user_id), 1) AS recall_10,
           sum(CASE WHEN t.work_id IS NOT NULL THEN 1.0 / ln(m.rk + 1.0) * ln(2.0) ELSE 0.0 END) AS dcg_10,
           avg(CASE WHEN p.work_id IS NOT NULL THEN 1.0 ELSE 0.0 END) AS pass_collision_10,
           avg(-ln(greatest(ww.raw_deg / (SELECT total_users FROM totals), 1e-9)) / ln(2.0)) AS novelty_bits
    FROM eval_seeds s
    JOIN models m ON m.work_id = s.seed_work
    LEFT JOIN eval_test t ON t.user_id = s.user_id AND t.work_id = m.other_id
    LEFT JOIN work_pass p ON p.user_id = s.user_id AND p.work_id = m.other_id
    JOIN eval_work_w ww ON ww.work_id = m.other_id
    GROUP BY m.model, s.user_id
)
SELECT model,
       count(*) AS evaluated_users,
       round(avg(recall_10)::numeric, 4) AS recall_at_10,
       round(avg(dcg_10)::numeric, 4) AS dcg_at_10,
       round(avg(pass_collision_10)::numeric, 4) AS pass_collision_at_10,
       round(avg(novelty_bits)::numeric, 3) AS avg_novelty_bits,
       (SELECT count(DISTINCT other_id) FROM models m2 WHERE m2.model = per_user.model) AS unique_works_recommended
FROM per_user
GROUP BY model
ORDER BY model;

ROLLBACK;
