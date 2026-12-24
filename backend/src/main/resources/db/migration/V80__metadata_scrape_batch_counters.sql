-- Pre-aggregated item status counters on music_metadata_scrape_batches.
-- Eliminates full-table GROUP BY / COUNT(*) scans on music_metadata_scrape_items
-- when opening or polling Admin -> Metadata Scrape and /api/admin/jobs overview.

ALTER TABLE music_metadata_scrape_batches
    ADD COLUMN IF NOT EXISTS total_count          BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS auto_applied_count   BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS manual_applied_count BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS review_count         BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS failed_count         BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS pending_count        BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS processing_count     BIGINT NOT NULL DEFAULT 0;

-- Backfill existing batches once from music_metadata_scrape_items.
UPDATE music_metadata_scrape_batches b
SET total_count          = agg.total_count,
    auto_applied_count   = agg.auto_applied_count,
    manual_applied_count = agg.manual_applied_count,
    review_count         = agg.review_count,
    failed_count         = agg.failed_count,
    pending_count        = agg.pending_count,
    processing_count     = agg.processing_count
FROM (
    SELECT batch_id,
           COUNT(*) AS total_count,
           COUNT(*) FILTER (WHERE status = 'AUTO_APPLIED')   AS auto_applied_count,
           COUNT(*) FILTER (WHERE status = 'MANUAL_APPLIED') AS manual_applied_count,
           COUNT(*) FILTER (WHERE status = 'REVIEW')         AS review_count,
           COUNT(*) FILTER (WHERE status = 'FAILED')         AS failed_count,
           COUNT(*) FILTER (WHERE status = 'PENDING')        AS pending_count,
           COUNT(*) FILTER (WHERE status = 'PROCESSING')     AS processing_count
    FROM music_metadata_scrape_items
    GROUP BY batch_id
) agg
WHERE b.id = agg.batch_id;

-- Statement-level triggers using transition tables so bulk inserts/updates/purges
-- apply at most one aggregated UPDATE per batch per SQL statement.
CREATE OR REPLACE FUNCTION ktv_sync_scrape_batch_counters_insert()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $ktv$
BEGIN
    UPDATE music_metadata_scrape_batches b
    SET total_count          = b.total_count + d.total_delta,
        auto_applied_count   = b.auto_applied_count + d.auto_applied_delta,
        manual_applied_count = b.manual_applied_count + d.manual_applied_delta,
        review_count         = b.review_count + d.review_delta,
        failed_count         = b.failed_count + d.failed_delta,
        pending_count        = b.pending_count + d.pending_delta,
        processing_count     = b.processing_count + d.processing_delta
    FROM (
        SELECT batch_id,
               COUNT(*) AS total_delta,
               COUNT(*) FILTER (WHERE status = 'AUTO_APPLIED')   AS auto_applied_delta,
               COUNT(*) FILTER (WHERE status = 'MANUAL_APPLIED') AS manual_applied_delta,
               COUNT(*) FILTER (WHERE status = 'REVIEW')         AS review_delta,
               COUNT(*) FILTER (WHERE status = 'FAILED')         AS failed_delta,
               COUNT(*) FILTER (WHERE status = 'PENDING')        AS pending_delta,
               COUNT(*) FILTER (WHERE status = 'PROCESSING')     AS processing_delta
        FROM new_rows
        GROUP BY batch_id
    ) d
    WHERE b.id = d.batch_id;
    RETURN NULL;
END
$ktv$;

CREATE OR REPLACE FUNCTION ktv_sync_scrape_batch_counters_update()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $ktv$
BEGIN
    UPDATE music_metadata_scrape_batches b
    SET total_count          = GREATEST(0, b.total_count + d.total_delta),
        auto_applied_count   = GREATEST(0, b.auto_applied_count + d.auto_applied_delta),
        manual_applied_count = GREATEST(0, b.manual_applied_count + d.manual_applied_delta),
        review_count         = GREATEST(0, b.review_count + d.review_delta),
        failed_count         = GREATEST(0, b.failed_count + d.failed_delta),
        pending_count        = GREATEST(0, b.pending_count + d.pending_delta),
        processing_count     = GREATEST(0, b.processing_count + d.processing_delta)
    FROM (
        SELECT batch_id,
               SUM(total_delta)          AS total_delta,
               SUM(auto_applied_delta)   AS auto_applied_delta,
               SUM(manual_applied_delta) AS manual_applied_delta,
               SUM(review_delta)         AS review_delta,
               SUM(failed_delta)         AS failed_delta,
               SUM(pending_delta)        AS pending_delta,
               SUM(processing_delta)     AS processing_delta
        FROM (
            SELECT n.batch_id,
                   1 AS total_delta,
                   CASE WHEN n.status = 'AUTO_APPLIED'   THEN 1 ELSE 0 END AS auto_applied_delta,
                   CASE WHEN n.status = 'MANUAL_APPLIED' THEN 1 ELSE 0 END AS manual_applied_delta,
                   CASE WHEN n.status = 'REVIEW'         THEN 1 ELSE 0 END AS review_delta,
                   CASE WHEN n.status = 'FAILED'         THEN 1 ELSE 0 END AS failed_delta,
                   CASE WHEN n.status = 'PENDING'        THEN 1 ELSE 0 END AS pending_delta,
                   CASE WHEN n.status = 'PROCESSING'     THEN 1 ELSE 0 END AS processing_delta
            FROM new_rows n
            JOIN old_rows o ON o.id = n.id
            WHERE o.status IS DISTINCT FROM n.status OR o.batch_id IS DISTINCT FROM n.batch_id
            UNION ALL
            SELECT o.batch_id,
                   -1 AS total_delta,
                   CASE WHEN o.status = 'AUTO_APPLIED'   THEN -1 ELSE 0 END AS auto_applied_delta,
                   CASE WHEN o.status = 'MANUAL_APPLIED' THEN -1 ELSE 0 END AS manual_applied_delta,
                   CASE WHEN o.status = 'REVIEW'         THEN -1 ELSE 0 END AS review_delta,
                   CASE WHEN o.status = 'FAILED'         THEN -1 ELSE 0 END AS failed_delta,
                   CASE WHEN o.status = 'PENDING'        THEN -1 ELSE 0 END AS pending_delta,
                   CASE WHEN o.status = 'PROCESSING'     THEN -1 ELSE 0 END AS processing_delta
            FROM old_rows o
            JOIN new_rows n ON n.id = o.id
            WHERE o.status IS DISTINCT FROM n.status OR o.batch_id IS DISTINCT FROM n.batch_id
        ) changes
        GROUP BY batch_id
    ) d
    WHERE b.id = d.batch_id;
    RETURN NULL;
END
$ktv$;

CREATE OR REPLACE FUNCTION ktv_sync_scrape_batch_counters_delete()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $ktv$
BEGIN
    UPDATE music_metadata_scrape_batches b
    SET total_count          = GREATEST(0, b.total_count - d.total_delta),
        auto_applied_count   = GREATEST(0, b.auto_applied_count - d.auto_applied_delta),
        manual_applied_count = GREATEST(0, b.manual_applied_count - d.manual_applied_delta),
        review_count         = GREATEST(0, b.review_count - d.review_delta),
        failed_count         = GREATEST(0, b.failed_count - d.failed_delta),
        pending_count        = GREATEST(0, b.pending_count - d.pending_delta),
        processing_count     = GREATEST(0, b.processing_count - d.processing_delta)
    FROM (
        SELECT batch_id,
               COUNT(*) AS total_delta,
               COUNT(*) FILTER (WHERE status = 'AUTO_APPLIED')   AS auto_applied_delta,
               COUNT(*) FILTER (WHERE status = 'MANUAL_APPLIED') AS manual_applied_delta,
               COUNT(*) FILTER (WHERE status = 'REVIEW')         AS review_delta,
               COUNT(*) FILTER (WHERE status = 'FAILED')         AS failed_delta,
               COUNT(*) FILTER (WHERE status = 'PENDING')        AS pending_delta,
               COUNT(*) FILTER (WHERE status = 'PROCESSING')     AS processing_delta
        FROM old_rows
        GROUP BY batch_id
    ) d
    WHERE b.id = d.batch_id;
    RETURN NULL;
END
$ktv$;

DROP TRIGGER IF EXISTS trg_scrape_items_counters_insert ON music_metadata_scrape_items;
CREATE TRIGGER trg_scrape_items_counters_insert
AFTER INSERT ON music_metadata_scrape_items
REFERENCING NEW TABLE AS new_rows
FOR EACH STATEMENT
EXECUTE FUNCTION ktv_sync_scrape_batch_counters_insert();

DROP TRIGGER IF EXISTS trg_scrape_items_counters_update ON music_metadata_scrape_items;
CREATE TRIGGER trg_scrape_items_counters_update
AFTER UPDATE ON music_metadata_scrape_items
REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
FOR EACH STATEMENT
EXECUTE FUNCTION ktv_sync_scrape_batch_counters_update();

DROP TRIGGER IF EXISTS trg_scrape_items_counters_delete ON music_metadata_scrape_items;
CREATE TRIGGER trg_scrape_items_counters_delete
AFTER DELETE ON music_metadata_scrape_items
REFERENCING OLD TABLE AS old_rows
FOR EACH STATEMENT
EXECUTE FUNCTION ktv_sync_scrape_batch_counters_delete();
