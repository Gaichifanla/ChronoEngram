-- ChronoEngram PostgreSQL Schema (V1)
-- Requires: PostgreSQL 16+, pgvector, pg_trgm

CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- 1. Core immutable bi-temporal memory events
CREATE TABLE IF NOT EXISTS memory_events (
    id                  VARCHAR(64) PRIMARY KEY,
    namespace           VARCHAR(128) NOT NULL DEFAULT 'default',
    user_id             VARCHAR(128) NOT NULL DEFAULT 'default',
    agent_id            VARCHAR(128) NOT NULL DEFAULT 'default',
    session_id          VARCHAR(128) NOT NULL DEFAULT '',
    topic_key           VARCHAR(256) NOT NULL DEFAULT '',
    event_type          VARCHAR(32)  NOT NULL DEFAULT 'OBSERVATION',
    title               TEXT         NOT NULL DEFAULT '',
    content             TEXT         NOT NULL,
    tags                TEXT[]       NOT NULL DEFAULT '{}',
    entities            TEXT[]       NOT NULL DEFAULT '{}',
    schema_label        VARCHAR(128) NOT NULL DEFAULT '',
    theme_label         VARCHAR(128) NOT NULL DEFAULT '',
    concept_label       VARCHAR(128) NOT NULL DEFAULT '',
    embedding           vector(512),
    occurred_start      TIMESTAMPTZ  NOT NULL,
    occurred_end        TIMESTAMPTZ  NOT NULL,
    occurred_range      TSTZRANGE    GENERATED ALWAYS AS (
                            tstzrange(occurred_start, GREATEST(occurred_start, occurred_end), '[]')
                        ) STORED,
    occurred_precision  VARCHAR(32)  NOT NULL DEFAULT 'INFERRED',
    occurred_expression TEXT         NOT NULL DEFAULT '',
    occurred_confidence DOUBLE PRECISION NOT NULL DEFAULT 0.55,
    learned_at          TIMESTAMPTZ  NOT NULL,
    source              VARCHAR(128) NOT NULL DEFAULT 'user',
    confidence          DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    deleted             BOOLEAN      NOT NULL DEFAULT FALSE,
    metadata            JSONB        NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX IF NOT EXISTS idx_memory_events_scope_learned
    ON memory_events (namespace, user_id, agent_id, learned_at DESC)
    WHERE NOT deleted;

CREATE INDEX IF NOT EXISTS idx_memory_events_scope_topic
    ON memory_events (namespace, topic_key, learned_at DESC)
    WHERE NOT deleted;

CREATE INDEX IF NOT EXISTS idx_memory_events_occurred_range
    ON memory_events USING GIST (occurred_range);

CREATE INDEX IF NOT EXISTS idx_memory_events_tags
    ON memory_events USING GIN (tags);

CREATE INDEX IF NOT EXISTS idx_memory_events_entities
    ON memory_events USING GIN (entities);

CREATE INDEX IF NOT EXISTS idx_memory_events_content_trgm
    ON memory_events USING GIN (content gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_memory_events_topic_trgm
    ON memory_events USING GIN (topic_key gin_trgm_ops);

CREATE INDEX IF NOT EXISTS idx_memory_events_embedding_hnsw
    ON memory_events USING hnsw (embedding vector_cosine_ops)
    WHERE embedding IS NOT NULL;

-- 2. Cognitive timeline relations (CONFIRMS, CORRECTS, UPDATES, RECALLS, SAME_TOPIC)
CREATE TABLE IF NOT EXISTS memory_event_relations (
    id            VARCHAR(64) PRIMARY KEY,
    namespace     VARCHAR(128) NOT NULL DEFAULT 'default',
    topic_key     VARCHAR(256) NOT NULL DEFAULT '',
    from_event_id VARCHAR(64)  NOT NULL REFERENCES memory_events(id) ON DELETE CASCADE,
    to_event_id   VARCHAR(64)  NOT NULL REFERENCES memory_events(id) ON DELETE CASCADE,
    relation_type VARCHAR(32)  NOT NULL,
    confidence    DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_memory_event_relations_scope_topic
    ON memory_event_relations (namespace, topic_key);

CREATE INDEX IF NOT EXISTS idx_memory_event_relations_from
    ON memory_event_relations (from_event_id);

CREATE INDEX IF NOT EXISTS idx_memory_event_relations_to
    ON memory_event_relations (to_event_id);

CREATE UNIQUE INDEX IF NOT EXISTS uq_memory_event_relations_edge
    ON memory_event_relations (namespace, from_event_id, to_event_id, relation_type);

-- 3. Hierarchical semantic memory graph nodes (Schema -> Theme -> Concept -> Trace)
CREATE TABLE IF NOT EXISTS memory_graph_nodes (
    id                VARCHAR(64) PRIMARY KEY,
    namespace         VARCHAR(128) NOT NULL DEFAULT 'default',
    layer             VARCHAR(32)  NOT NULL,
    label             TEXT         NOT NULL,
    summary           TEXT         NOT NULL DEFAULT '',
    content           TEXT         NOT NULL DEFAULT '',
    keywords          TEXT[]       NOT NULL DEFAULT '{}',
    entities          TEXT[]       NOT NULL DEFAULT '{}',
    confidence        DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    importance        INTEGER      NOT NULL DEFAULT 1,
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    last_activated_at TIMESTAMPTZ  NOT NULL,
    activation_count  BIGINT       NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_memory_graph_nodes_scope_layer_label
    ON memory_graph_nodes (namespace, layer, label);

-- 4. Hierarchical / temporal graph links (with optional validity window for future fact edges)
CREATE TABLE IF NOT EXISTS memory_graph_links (
    id           VARCHAR(64) PRIMARY KEY,
    namespace    VARCHAR(128) NOT NULL DEFAULT 'default',
    from_node_id VARCHAR(64)  NOT NULL,
    to_node_id   VARCHAR(64)  NOT NULL,
    link_type    VARCHAR(32)  NOT NULL,
    weight       DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    confidence   DOUBLE PRECISION NOT NULL DEFAULT 1.0,
    valid_from   TIMESTAMPTZ,
    valid_to     TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_memory_graph_links_from
    ON memory_graph_links (namespace, from_node_id);

CREATE INDEX IF NOT EXISTS idx_memory_graph_links_to
    ON memory_graph_links (namespace, to_node_id);

CREATE UNIQUE INDEX IF NOT EXISTS uq_memory_graph_links_edge
    ON memory_graph_links (namespace, from_node_id, to_node_id, link_type);
