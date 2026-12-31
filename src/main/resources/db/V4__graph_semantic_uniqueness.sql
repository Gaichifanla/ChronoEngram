-- ChronoEngram Hierarchical Graph Semantic Node Uniqueness Migration (V4)
-- Safely merges any legacy duplicate non-TRACE semantic nodes (SCHEMA / THEME / CONCEPT),
-- remaps and deduplicates their incident links, and creates a partial unique index to enforce
-- cross-process semantic node uniqueness at the database layer.

-- 1. Insert canonicalized copies of links referencing duplicate semantic nodes (deduped before upsert)
WITH canonical AS (
    SELECT id,
           FIRST_VALUE(id) OVER (
               PARTITION BY namespace, layer, label
               ORDER BY created_at ASC, id ASC
           ) AS keep_id
    FROM memory_graph_nodes
    WHERE layer <> 'TRACE'
),
dups AS (
    SELECT id AS dup_id, keep_id
    FROM canonical
    WHERE id <> keep_id
),
remapped AS (
    SELECT DISTINCT ON (
               l.namespace,
               COALESCE(df.keep_id, l.from_node_id),
               COALESCE(dt.keep_id, l.to_node_id),
               l.link_type
           )
           'm-' || md5(
               l.namespace || ':' ||
               COALESCE(df.keep_id, l.from_node_id) || ':' ||
               COALESCE(dt.keep_id, l.to_node_id) || ':' ||
               l.link_type
           ) AS new_id,
           l.namespace,
           COALESCE(df.keep_id, l.from_node_id) AS new_from,
           COALESCE(dt.keep_id, l.to_node_id) AS new_to,
           l.link_type,
           l.weight,
           l.confidence,
           l.valid_from,
           l.valid_to,
           l.created_at,
           l.updated_at
    FROM memory_graph_links l
    LEFT JOIN dups df ON df.dup_id = l.from_node_id
    LEFT JOIN dups dt ON dt.dup_id = l.to_node_id
    WHERE (df.dup_id IS NOT NULL OR dt.dup_id IS NOT NULL)
      AND COALESCE(df.keep_id, l.from_node_id) <> COALESCE(dt.keep_id, l.to_node_id)
    ORDER BY l.namespace,
             COALESCE(df.keep_id, l.from_node_id),
             COALESCE(dt.keep_id, l.to_node_id),
             l.link_type,
             l.weight DESC,
             l.confidence DESC,
             l.created_at ASC
)
INSERT INTO memory_graph_links (
    id, namespace, from_node_id, to_node_id, link_type,
    weight, confidence, valid_from, valid_to, created_at, updated_at
)
SELECT new_id, namespace, new_from, new_to, link_type,
       weight, confidence, valid_from, valid_to, created_at, updated_at
FROM remapped
ON CONFLICT (namespace, from_node_id, to_node_id, link_type) DO UPDATE SET
    weight = GREATEST(memory_graph_links.weight, EXCLUDED.weight),
    confidence = GREATEST(memory_graph_links.confidence, EXCLUDED.confidence),
    updated_at = GREATEST(memory_graph_links.updated_at, EXCLUDED.updated_at);

-- 2. Remove old links still pointing at duplicate semantic node IDs
WITH canonical AS (
    SELECT id,
           FIRST_VALUE(id) OVER (
               PARTITION BY namespace, layer, label
               ORDER BY created_at ASC, id ASC
           ) AS keep_id
    FROM memory_graph_nodes
    WHERE layer <> 'TRACE'
),
dups AS (
    SELECT id AS dup_id
    FROM canonical
    WHERE id <> keep_id
)
DELETE FROM memory_graph_links l
WHERE l.from_node_id IN (SELECT dup_id FROM dups)
   OR l.to_node_id IN (SELECT dup_id FROM dups);

-- 3. Remove merged duplicate semantic nodes
WITH canonical AS (
    SELECT id,
           FIRST_VALUE(id) OVER (
               PARTITION BY namespace, layer, label
               ORDER BY created_at ASC, id ASC
           ) AS keep_id
    FROM memory_graph_nodes
    WHERE layer <> 'TRACE'
)
DELETE FROM memory_graph_nodes n
USING canonical c
WHERE n.id = c.id AND c.id <> c.keep_id;

-- 4. Enforce cross-process uniqueness for non-TRACE semantic nodes
CREATE UNIQUE INDEX IF NOT EXISTS uq_memory_graph_semantic_node
    ON memory_graph_nodes (namespace, layer, label)
    WHERE layer <> 'TRACE';
