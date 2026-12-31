-- ChronoEngram Derived Index Consistency Migration (V3)
-- Safely deduplicates legacy derived edges before creating unique constraints,
-- and introduces assoc_indexed_events for cross-process atomic associative indexing idempotency.

-- 1. Deduplicate legacy memory_event_relations before enforcing edge uniqueness
DELETE FROM memory_event_relations a
USING (
    SELECT id,
           ROW_NUMBER() OVER (
               PARTITION BY namespace, from_event_id, to_event_id, relation_type
               ORDER BY confidence DESC, created_at ASC, id ASC
           ) AS rn
    FROM memory_event_relations
) ranked
WHERE a.id = ranked.id AND ranked.rn > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_memory_event_relations_edge
    ON memory_event_relations (namespace, from_event_id, to_event_id, relation_type);

-- 2. Deduplicate legacy memory_graph_links before enforcing edge uniqueness
DELETE FROM memory_graph_links a
USING (
    SELECT id,
           ROW_NUMBER() OVER (
               PARTITION BY namespace, from_node_id, to_node_id, link_type
               ORDER BY weight DESC, confidence DESC, created_at ASC, id ASC
           ) AS rn
    FROM memory_graph_links
) ranked
WHERE a.id = ranked.id AND ranked.rn > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_memory_graph_links_edge
    ON memory_graph_links (namespace, from_node_id, to_node_id, link_type);

-- 3. Cross-process atomic idempotency claim table for associative indexing
CREATE TABLE IF NOT EXISTS assoc_indexed_events (
    namespace  VARCHAR(128) NOT NULL DEFAULT 'default',
    event_id   VARCHAR(64)  NOT NULL REFERENCES memory_events(id) ON DELETE CASCADE,
    indexed_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (namespace, event_id)
);

-- Backfill already-indexed events from V2 postings on upgrade
INSERT INTO assoc_indexed_events (namespace, event_id)
SELECT DISTINCT namespace, event_id
FROM assoc_engram_postings
ON CONFLICT (namespace, event_id) DO NOTHING;
