-- ChronoEngram Sparse Associative Memory Schema (V2)
-- Database-native lossless associative index: units dictionary, directed multi-relation synapses, and Unit->Event inverted postings.

-- 1. Sparse concept / entity / phrase units dictionary (scoped by namespace)
CREATE TABLE IF NOT EXISTS assoc_units (
    id                VARCHAR(64) PRIMARY KEY,
    namespace         VARCHAR(128) NOT NULL DEFAULT 'default',
    unit_type         VARCHAR(32)  NOT NULL,
    label             TEXT         NOT NULL,
    normalized_label  TEXT         NOT NULL,
    doc_freq          BIGINT       NOT NULL DEFAULT 1,
    degree            INTEGER      NOT NULL DEFAULT 0,
    activation_count  BIGINT       NOT NULL DEFAULT 0,
    stability         DOUBLE PRECISION NOT NULL DEFAULT 0.45,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    last_activated_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    UNIQUE (namespace, normalized_label)
);

CREATE INDEX IF NOT EXISTS idx_assoc_units_ns_label
    ON assoc_units (namespace, normalized_label);

CREATE INDEX IF NOT EXISTS idx_assoc_units_ns_trgm
    ON assoc_units USING GIN (normalized_label gin_trgm_ops);

-- 2. Directed, multi-relation sparse synapses (graph adjacency list)
CREATE TABLE IF NOT EXISTS assoc_synapses (
    namespace            VARCHAR(128) NOT NULL DEFAULT 'default',
    from_unit_id         VARCHAR(64)  NOT NULL REFERENCES assoc_units(id) ON DELETE CASCADE,
    to_unit_id           VARCHAR(64)  NOT NULL REFERENCES assoc_units(id) ON DELETE CASCADE,
    relation_kind        VARCHAR(24)  NOT NULL DEFAULT 'CO_OCCUR',
    co_count             BIGINT       NOT NULL DEFAULT 1,
    weight               DOUBLE PRECISION NOT NULL DEFAULT 0.1,
    last_strengthened_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (namespace, from_unit_id, to_unit_id, relation_kind)
);

-- Hot-path spreading index: fetch top-M strongest outgoing synapses per unit in O(log N)
CREATE INDEX IF NOT EXISTS idx_assoc_synapses_spread
    ON assoc_synapses (namespace, from_unit_id, relation_kind, weight DESC);

CREATE INDEX IF NOT EXISTS idx_assoc_synapses_spread_all
    ON assoc_synapses (namespace, from_unit_id, weight DESC);

-- 3. Unit -> Event inverted posting list (eliminates full-table engram scans)
CREATE TABLE IF NOT EXISTS assoc_engram_postings (
    namespace   VARCHAR(128) NOT NULL DEFAULT 'default',
    unit_id     VARCHAR(64)  NOT NULL REFERENCES assoc_units(id) ON DELETE CASCADE,
    event_id    VARCHAR(64)  NOT NULL REFERENCES memory_events(id) ON DELETE CASCADE,
    strength    DOUBLE PRECISION NOT NULL,
    engram_norm DOUBLE PRECISION NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (namespace, unit_id, event_id)
);

CREATE INDEX IF NOT EXISTS idx_assoc_postings_lookup
    ON assoc_engram_postings (namespace, unit_id, strength DESC, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_assoc_postings_event
    ON assoc_engram_postings (namespace, event_id);

-- 4. LSM-style background consolidation watermark, compaction state, and O(1) engram counter
CREATE TABLE IF NOT EXISTS assoc_compaction_state (
    namespace                 VARCHAR(128) PRIMARY KEY,
    last_processed_learned_at TIMESTAMPTZ,
    last_compacted_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    last_major_at             TIMESTAMPTZ,
    runs_count                BIGINT       NOT NULL DEFAULT 0,
    engram_count              BIGINT       NOT NULL DEFAULT 0
);

ALTER TABLE assoc_compaction_state
    ADD COLUMN IF NOT EXISTS engram_count BIGINT NOT NULL DEFAULT 0;
