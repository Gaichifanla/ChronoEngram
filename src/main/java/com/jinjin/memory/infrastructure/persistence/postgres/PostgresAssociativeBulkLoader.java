package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring.DirectedEdge;
import com.jinjin.memory.infrastructure.associative.EncodedUnit;
import com.jinjin.memory.infrastructure.associative.SparseUnitEncoder;
import com.jinjin.memory.infrastructure.util.SnowflakeIdGenerator;
import com.jinjin.memory.infrastructure.util.TextNormalizer;
import org.postgresql.PGConnection;
import org.postgresql.copy.CopyManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * High-throughput streaming PostgreSQL 16 COPY loader for 10M+ scale benchmarks and offline migrations.
 * Streams events and postings directly to PostgreSQL via CopyManager in bounded chunks so JVM heap stays flat.
 */
public class PostgresAssociativeBulkLoader {
    private static final int MAX_OUTGOING_PER_UNIT = AssociativeScoring.DEFAULT_MAX_OUTGOING_PER_UNIT;
    private static final int MAX_TRACKED_SYNAPSE_EDGES = 6_000_000;

    public record BulkLoadResult(
            long eventsLoaded,
            long unitsLoaded,
            long synapsesLoaded,
            long postingsLoaded,
            long copyElapsedMs,
            long finalizeElapsedMs
    ) {
    }

    private static final class UnitAccumulator {
        final String id;
        MemoryUnitType type;
        final String label;
        final String normalizedLabel;
        long docFreq;

        UnitAccumulator(String id, MemoryUnitType type, String label, String normalizedLabel) {
            this.id = id;
            this.type = type;
            this.label = label;
            this.normalizedLabel = normalizedLabel;
            this.docFreq = 0L;
        }
    }

    private final DataSource dataSource;
    private final PostgresConfig config;
    private final SparseUnitEncoder encoder;
    private final SnowflakeIdGenerator idGenerator = SnowflakeIdGenerator.defaultGenerator();

    private final Map<String, UnitAccumulator> unitsByNorm = new HashMap<>(65_536);
    private final Map<String, UnitAccumulator> unitsById = new HashMap<>(65_536);
    private final Map<DirectedEdge, Long> coCounts = new HashMap<>(262_144);

    private long eventsLoaded = 0L;
    private long postingsLoaded = 0L;
    private long copyElapsedNs = 0L;

    public PostgresAssociativeBulkLoader(DataSource dataSource, PostgresConfig config, SparseUnitEncoder encoder) {
        this.dataSource = dataSource;
        this.config = config;
        this.encoder = encoder;
    }

    /**
     * Streams a single batch of events into memory_events, newly discovered assoc_units, and assoc_engram_postings
     * via PostgreSQL native COPY FROM STDIN.
     */
    public void ingestBatch(List<MemoryEvent> batch) throws IOException {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        long t0 = System.nanoTime();
        StringBuilder eventsBuf = new StringBuilder(batch.size() * 256);
        StringBuilder newUnitsBuf = new StringBuilder(4096);
        StringBuilder postingsBuf = new StringBuilder(batch.size() * 512);
        Instant now = Instant.now();

        List<List<EncodedUnit>> batchEncoded = batch.parallelStream()
                .map(e -> (e == null || e.deleted()) ? List.<EncodedUnit>of() : encoder.encodeRecord(e))
                .toList();

        for (int bIdx = 0; bIdx < batch.size(); bIdx++) {
            MemoryEvent event = batch.get(bIdx);
            if (event == null || event.deleted()) {
                continue;
            }
            appendEventCopyRow(eventsBuf, event);
            eventsLoaded++;

            List<EncodedUnit> encoded = batchEncoded.get(bIdx);
            if (encoded.isEmpty()) {
                continue;
            }

            double normSq = 0.0;
            List<UnitAccumulator> eventUnits = new ArrayList<>(encoded.size());
            List<Double> strengths = new ArrayList<>(encoded.size());
            for (EncodedUnit eu : encoded) {
                String norm = TextNormalizer.normalize(eu.label());
                UnitAccumulator acc = unitsByNorm.get(norm);
                if (acc == null) {
                    acc = new UnitAccumulator(idGenerator.nextIdString(), eu.type(), eu.label(), norm);
                    unitsByNorm.put(norm, acc);
                    unitsById.put(acc.id, acc);
                    appendUnitCopyRow(newUnitsBuf, acc, now);
                } else {
                    acc.type = AssociativeScoring.preferredType(acc.type, eu.type());
                }
                acc.docFreq++;
                eventUnits.add(acc);
                strengths.add(eu.strength());
                normSq += eu.strength() * eu.strength();
            }

            double engramNorm = Math.sqrt(Math.max(normSq, 1e-4));
            Instant postingTs = event.occurredTime() != null ? event.occurredTime().start() : now;
            for (int i = 0; i < eventUnits.size(); i++) {
                appendPostingCopyRow(postingsBuf, eventUnits.get(i).id, event.id(), strengths.get(i), engramNorm, postingTs);
                postingsLoaded++;
            }

            // Track directed co-occurrences among non-Hub units within memory cap
            if (coCounts.size() < MAX_TRACKED_SYNAPSE_EDGES) {
                List<String> nonHubIds = new ArrayList<>(eventUnits.size());
                for (UnitAccumulator u : eventUnits) {
                    if (u.type == MemoryUnitType.SCHEMA) {
                        continue;
                    }
                    if (eventsLoaded >= 500 && u.docFreq >= 200
                            && ((double) u.docFreq / eventsLoaded) > AssociativeScoring.HUB_MAX_CORPUS_RATIO) {
                        continue;
                    }
                    if (!nonHubIds.contains(u.id)) {
                        nonHubIds.add(u.id);
                    }
                }
                for (int i = 0; i < nonHubIds.size(); i++) {
                    String fromId = nonHubIds.get(i);
                    for (int j = 0; j < nonHubIds.size(); j++) {
                        if (i == j) {
                            continue;
                        }
                        coCounts.merge(new DirectedEdge(fromId, nonHubIds.get(j)), 1L, Long::sum);
                    }
                }
            }
        }

        try {
            PostgresJdbc.inTransactionVoid(dataSource, "PostgreSQL COPY 批量灌库失败", conn -> {
                CopyManager copyManager = conn.unwrap(PGConnection.class).getCopyAPI();
                if (!eventsBuf.isEmpty()) {
                    copyManager.copyIn(
                            "COPY memory_events (id, namespace, user_id, agent_id, session_id, topic_key, event_type, "
                                    + "title, content, tags, entities, schema_label, theme_label, concept_label, "
                                    + "occurred_start, occurred_end, occurred_precision, occurred_expression, "
                                    + "occurred_confidence, learned_at, source, confidence, deleted) FROM STDIN",
                            new StringReader(eventsBuf.toString())
                    );
                }
                if (!newUnitsBuf.isEmpty()) {
                    copyManager.copyIn(
                            "COPY assoc_units (id, namespace, unit_type, label, normalized_label, doc_freq, "
                                    + "activation_count, stability, created_at, last_activated_at) FROM STDIN",
                            new StringReader(newUnitsBuf.toString())
                    );
                }
                if (!postingsBuf.isEmpty()) {
                    copyManager.copyIn(
                            "COPY assoc_engram_postings (namespace, unit_id, event_id, strength, engram_norm, created_at) FROM STDIN",
                            new StringReader(postingsBuf.toString())
                    );
                }
            });
        } finally {
            copyElapsedNs += (System.nanoTime() - t0);
        }
    }

    /**
     * Finalizes unit doc_freq stats, computes top-64 directed PMI * IDF synapses, COPYs synapses,
     * syncs assoc_compaction_state.engram_count, and runs ANALYZE on all associative tables.
     */
    public BulkLoadResult finishAndAnalyze() throws IOException {
        long tFinalize = System.nanoTime();
        long totalDocs = Math.max(1L, eventsLoaded);
        Instant now = Instant.now();

        // 1. Compute top-64 directed non-Hub synapses via shared AssociativeScoring
        List<Synapse> rawSynapses = new ArrayList<>();
        for (Map.Entry<DirectedEdge, Long> entry : coCounts.entrySet()) {
            DirectedEdge edge = entry.getKey();
            UnitAccumulator from = unitsById.get(edge.fromUnitId());
            UnitAccumulator to = unitsById.get(edge.toUnitId());
            if (from == null || to == null
                    || AssociativeScoring.isHub(from.type, from.docFreq, totalDocs)
                    || AssociativeScoring.isHub(to.type, to.docFreq, totalDocs)) {
                continue;
            }
            double weight = AssociativeScoring.directedWeight(entry.getValue(), from.docFreq, to.docFreq, totalDocs);
            if (weight < AssociativeScoring.DEFAULT_MIN_SYNAPSE_WEIGHT) {
                continue;
            }
            rawSynapses.add(new Synapse(from.id, to.id, Synapse.RELATION_CO_OCCUR, weight, entry.getValue(), now));
        }
        List<Synapse> cappedSynapses = AssociativeScoring.capOutgoingSynapses(rawSynapses, MAX_OUTGOING_PER_UNIT);

        long synapsesLoaded = PostgresJdbc.inTransaction(dataSource, "PostgreSQL COPY 收尾统计失败", conn -> {
            CopyManager copyManager = conn.unwrap(PGConnection.class).getCopyAPI();
            // 2. Bulk update final doc_freq & stability on assoc_units via temp staging table
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TEMP TABLE tmp_unit_stats (id VARCHAR(64), unit_type VARCHAR(32), doc_freq BIGINT, stability DOUBLE PRECISION) ON COMMIT DROP");
            }
            StringBuilder statsBuf = new StringBuilder(unitsById.size() * 48);
            for (UnitAccumulator u : unitsById.values()) {
                double stability = AssociativeScoring.stabilityForDocFreq(u.docFreq);
                statsBuf.append(escapeCopy(u.id)).append('\t')
                        .append(u.type.name()).append('\t')
                        .append(u.docFreq).append('\t')
                        .append(stability).append('\n');
            }
            if (!statsBuf.isEmpty()) {
                copyManager.copyIn("COPY tmp_unit_stats (id, unit_type, doc_freq, stability) FROM STDIN",
                        new StringReader(statsBuf.toString()));
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE assoc_units u SET unit_type = t.unit_type, doc_freq = t.doc_freq, stability = t.stability "
                            + "FROM tmp_unit_stats t WHERE u.namespace = ? AND u.id = t.id")) {
                ps.setString(1, config.namespace());
                ps.executeUpdate();
            }

            // 3. COPY capped top-64 synapses in chunks
            long loaded = 0L;
            StringBuilder synBuf = new StringBuilder(1 << 20);
            for (Synapse s : cappedSynapses) {
                synBuf.append(escapeCopy(config.namespace())).append('\t')
                        .append(escapeCopy(s.fromUnitId())).append('\t')
                        .append(escapeCopy(s.toUnitId())).append('\t')
                        .append(escapeCopy(s.relationKind())).append('\t')
                        .append(s.coActivationCount()).append('\t')
                        .append(s.weight()).append('\t')
                        .append(s.lastStrengthenedAt()).append('\n');
                loaded++;
                if (synBuf.length() >= (1 << 20)) {
                    copyManager.copyIn(
                            "COPY assoc_synapses (namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) FROM STDIN",
                            new StringReader(synBuf.toString())
                    );
                    synBuf.setLength(0);
                }
            }
            if (!synBuf.isEmpty()) {
                copyManager.copyIn(
                        "COPY assoc_synapses (namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) FROM STDIN",
                        new StringReader(synBuf.toString())
                );
            }

            // 4. Sync O(1) engram_count in assoc_compaction_state
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO assoc_compaction_state (namespace, last_compacted_at, runs_count, engram_count) "
                            + "VALUES (?, NOW(), 0, ?) "
                            + "ON CONFLICT (namespace) DO UPDATE SET engram_count = EXCLUDED.engram_count")) {
                ps.setString(1, config.namespace());
                ps.setLong(2, eventsLoaded);
                ps.executeUpdate();
            }
            return loaded;
        });

        // 5. Refresh PostgreSQL planner statistics so recursive CTE & LATERAL plans pick optimal index scans
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("ANALYZE memory_events");
            st.execute("ANALYZE assoc_units");
            st.execute("ANALYZE assoc_synapses");
            st.execute("ANALYZE assoc_engram_postings");
        } catch (SQLException e) {
            throw new IOException("PostgreSQL COPY ANALYZE 失败: " + e.getMessage(), e);
        }

        long finalizeMs = (System.nanoTime() - tFinalize) / 1_000_000L;
        return new BulkLoadResult(
                eventsLoaded,
                unitsById.size(),
                synapsesLoaded,
                postingsLoaded,
                copyElapsedNs / 1_000_000L,
                finalizeMs
        );
    }

    private void appendEventCopyRow(StringBuilder sb, MemoryEvent e) {
        sb.append(escapeCopy(e.id())).append('\t')
                .append(escapeCopy(config.namespace())).append('\t')
                .append(escapeCopy(config.userId())).append('\t')
                .append(escapeCopy(config.agentId())).append('\t')
                .append("").append('\t')
                .append(escapeCopy(e.topicKey())).append('\t')
                .append(e.eventType().name()).append('\t')
                .append(escapeCopy(e.title())).append('\t')
                .append(escapeCopy(e.content())).append('\t')
                .append(escapeCopy(toPgTextArray(e.tags()))).append('\t')
                .append(escapeCopy(toPgTextArray(e.entities()))).append('\t')
                .append(escapeCopy(e.schemaLabel())).append('\t')
                .append(escapeCopy(e.themeLabel())).append('\t')
                .append(escapeCopy(e.conceptLabel())).append('\t')
                .append(e.occurredTime().start()).append('\t')
                .append(e.occurredTime().end()).append('\t')
                .append(e.occurredTime().precision().name()).append('\t')
                .append(escapeCopy(e.occurredTime().originalExpression())).append('\t')
                .append(e.occurredTime().confidence()).append('\t')
                .append(e.learnedAt()).append('\t')
                .append(escapeCopy(e.source())).append('\t')
                .append(e.confidence()).append('\t')
                .append("f").append('\n');
    }

    private void appendUnitCopyRow(StringBuilder sb, UnitAccumulator u, Instant now) {
        sb.append(escapeCopy(u.id)).append('\t')
                .append(escapeCopy(config.namespace())).append('\t')
                .append(u.type.name()).append('\t')
                .append(escapeCopy(u.label)).append('\t')
                .append(escapeCopy(u.normalizedLabel)).append('\t')
                .append(1L).append('\t')
                .append(0L).append('\t')
                .append(0.45).append('\t')
                .append(now).append('\t')
                .append(now).append('\n');
    }

    private void appendPostingCopyRow(StringBuilder sb, String unitId, String eventId, double strength, double norm, Instant createdAt) {
        sb.append(escapeCopy(config.namespace())).append('\t')
                .append(escapeCopy(unitId)).append('\t')
                .append(escapeCopy(eventId)).append('\t')
                .append(strength).append('\t')
                .append(norm).append('\t')
                .append(createdAt).append('\n');
    }

    static String escapeCopy(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            switch (ch) {
                case '\\' -> out.append("\\\\");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    static String toPgTextArray(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String v = values.get(i) == null ? "" : values.get(i);
            sb.append('"');
            for (int j = 0; j < v.length(); j++) {
                char c = v.charAt(j);
                if (c == '\\' || c == '"') {
                    sb.append('\\');
                }
                sb.append(c);
            }
            sb.append('"');
        }
        sb.append('}');
        return sb.toString();
    }
}
