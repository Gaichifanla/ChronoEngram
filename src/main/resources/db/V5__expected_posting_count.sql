-- ChronoEngram Partial Posting Completeness Migration (V5)
-- Stores expected_posting_count per claimed event in assoc_indexed_events so partial posting
-- corruption (e.g. 1 of 3 postings deleted) is detected and repaired without double-counting.

ALTER TABLE assoc_indexed_events
    ADD COLUMN IF NOT EXISTS expected_posting_count INTEGER NOT NULL DEFAULT 1;

UPDATE assoc_indexed_events i
SET expected_posting_count = GREATEST(1, COALESCE((
    SELECT COUNT(*)::integer
    FROM assoc_engram_postings p
    WHERE p.namespace = i.namespace AND p.event_id = i.event_id
), 1))
WHERE i.expected_posting_count <= 1;
