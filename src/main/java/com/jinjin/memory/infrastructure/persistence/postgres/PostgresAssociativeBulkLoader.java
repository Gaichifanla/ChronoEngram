package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeMemoryEngine;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * High-throughput streaming PostgreSQL 16 COPY loader for 10M+ scale benchmarks and offline migrations.
 * Streams events and postings directly to PostgreSQL via CopyManager in bounded chunks so JVM heap stays flat.
 */
public class PostgresAssociativeBulkLoader {
    private static final int MAX_OUTGOING_PER_UNIT = 64;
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
    private final Map<String, Long> coCounts = new HashMap<>(262_144);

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
                    acc.type = preferredType(acc.type, eu.type());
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
                    if (eventsLoaded >= 500 && u.docFreq >= 200 && ((double) u.docFreq / eventsLoaded) > 0.12) {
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
                        coCounts.merge(fromId + "->" + nonHubIds.get(j), 1L, Long::sum);
                    }
                }
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            PGConnection pgConn = conn.unwrap(PGConnection.class);
            CopyManager copyManager = pgConn.getCopyAPI();
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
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
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(prevAuto);
            }
        } catch (SQLException e) {
            throw new IOException("PostgreSQL COPY 批量灌库失败: " + e.getMessage(), e);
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

        // 1. Compute top-64 directed non-Hub synapses
        Map<String, List<Synapse>> outgoingByFrom = new HashMap<>();
        for (Map.Entry<String, Long> entry : coCounts.entrySet()) {
            String[] parts = entry.getKey().split("->", 2);
            UnitAccumulator from = unitsById.get(parts[0]);
            UnitAccumulator to = unitsById.get(parts[1]);
            if (from == null || to == null || isHub(from, totalDocs) || isHub(to, totalDocs)) {
                continue;
            }
            double weight = directedWeight(entry.getValue(), from.docFreq, to.docFreq, totalDocs);
            if (weight < 0.025) {
                continue;
            }
            outgoingByFrom.computeIfAbsent(from.id, ignored -> new ArrayList<>())
                    .add(new Synapse(from.id, to.id, Synapse.RELATION_CO_OCCUR, weight, entry.getValue(), now));
        }

        long synapsesLoaded = 0L;
        try (Connection conn = dataSource.getConnection()) {
            PGConnection pgConn = conn.unwrap(PGConnection.class);
            CopyManager copyManager = pgConn.getCopyAPI();
            boolean prevAuto = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 2. Bulk update final doc_freq & stability on assoc_units via temp staging table
                try (Statement st = conn.createStatement()) {
                    st.execute("CREATE TEMP TABLE tmp_unit_stats (id VARCHAR(64), unit_type VARCHAR(32), doc_freq BIGINT, stability DOUBLE PRECISION) ON COMMIT DROP");
                }
                StringBuilder statsBuf = new StringBuilder(unitsById.size() * 48);
                for (UnitAccumulator u : unitsById.values()) {
                    double stability = Math.min(0.99, 0.45 + Math.log1p(u.docFreq) / 12.0);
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
                StringBuilder synBuf = new StringBuilder(1 << 20);
                for (List<Synapse> edges : outgoingByFrom.values()) {
                    if (edges.size() > MAX_OUTGOING_PER_UNIT) {
                        edges.sort(Comparator.comparingDouble(Synapse::weight).reversed()
                                .thenComparing(Comparator.comparingLong(Synapse::coActivationCount).reversed()));
                        edges = edges.subList(0, MAX_OUTGOING_PER_UNIT);
                    }
                    for (Synapse s : edges) {
                        synBuf.append(escapeCopy(config.namespace())).append('\t')
                                .append(escapeCopy(s.fromUnitId())).append('\t')
                                .append(escapeCopy(s.toUnitId())).append('\t')
                                .append(escapeCopy(s.relationKind())).append('\t')
                                .append(s.coActivationCount()).append('\t')
                                .append(s.weight()).append('\t')
                                .append(s.lastStrengthenedAt()).append('\n');
                        synapsesLoaded++;
                        if (synBuf.length() >= (1 << 20)) {
                            copyManager.copyIn(
                                    "COPY assoc_synapses (namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) FROM STDIN",
                                    new StringReader(synBuf.toString())
                            );
                            synBuf.setLength(0);
                        }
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

                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(prevAuto);
            }

            // 5. Refresh PostgreSQL planner statistics so recursive CTE & LATERAL plans pick optimal index scans
            try (Statement st = conn.createStatement()) {
                st.execute("ANALYZE memory_events");
                st.execute("ANALYZE assoc_units");
                st.execute("ANALYZE assoc_synapses");
                st.execute("ANALYZE assoc_engram_postings");
            }
        } catch (SQLException e) {
            throw new IOException("PostgreSQL COPY 收尾统计与 ANALYZE 失败: " + e.getMessage(), e);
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

    private static boolean isHub(UnitAccumulator u, long totalDocs) {
        if (u.type == MemoryUnitType.SCHEMA) {
            return true;
        }
        return totalDocs >= 30 && u.docFreq >= 20 && ((double) u.docFreq / totalDocs) > 0.12;
    }

    private static double directedWeight(long coCount, long fromDocFreq, long toDocFreq, long totalDocs) {
        double condProb = (double) coCount / (Math.max(1L, fromDocFreq) + 0.8);
        long n = Math.max(2L, totalDocs);
        long df = Math.max(1L, Math.min(toDocFreq, n));
        double idfB = Math.max(0.15, Math.min(1.0,
                Math.log1p((double) (n + 1) / (df + 1)) / Math.log1p((double) (n + 2) / 2.0)));
        double raw = condProb * (0.25 + 0.75 * idfB);
        return Math.max(0.02, Math.min(0.99, raw));
    }

    private static MemoryUnitType preferredType(MemoryUnitType existing, MemoryUnitType incoming) {
        return typePriority(incoming) < typePriority(existing) ? incoming : existing;
    }

    private static int typePriority(MemoryUnitType type) {
        return switch (type) {
            case ENTITY -> 0;
            case CONCEPT -> 1;
            case FEATURE -> 2;
            case THEME -> 3;
            case SCHEMA -> 4;
        };
    }
}
