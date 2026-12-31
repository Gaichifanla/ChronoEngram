package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.persistence.AssociativeMemoryRepository;
import com.jinjin.memory.infrastructure.util.TextNormalizer;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PostgreSQL 16 native implementation of {@link AssociativeMemoryRepository}.
 * Uses B-Tree, pg_trgm GIN, lateral top-M synapse indexes, and inverted Unit -> Event postings
 * so both writes and multi-hop spreading recall scale without full-table scans.
 */
public class PostgresAssociativeMemoryRepository implements AssociativeMemoryRepository {
    private static final int BATCH_SIZE = 500;

    private final DataSource dataSource;
    private final String namespace;

    public PostgresAssociativeMemoryRepository(DataSource dataSource, PostgresConfig config) {
        this.dataSource = dataSource;
        this.namespace = config.namespace();
    }

    @Override
    public long countEngrams() throws IOException {
        String sql = "SELECT COUNT(DISTINCT event_id) FROM assoc_engram_postings WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IOException("统计 PostgreSQL assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public AssociativeMemoryStats stats() throws IOException {
        String sql = "SELECT "
                + "(SELECT COUNT(*) FROM assoc_units WHERE namespace = ?) AS units_cnt, "
                + "(SELECT COUNT(*) FROM assoc_synapses WHERE namespace = ?) AS synapses_cnt, "
                + "(SELECT COUNT(DISTINCT event_id) FROM assoc_engram_postings WHERE namespace = ?) AS engrams_cnt";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, namespace);
            ps.setString(3, namespace);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new AssociativeMemoryStats(
                            rs.getInt("units_cnt"),
                            rs.getInt("synapses_cnt"),
                            rs.getInt("engrams_cnt")
                    );
                }
                return new AssociativeMemoryStats(0, 0, 0);
            }
        } catch (SQLException e) {
            throw new IOException("读取 PostgreSQL 联想记忆统计失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryUnit> findUnitsByNormalizedLabels(Collection<String> normalizedLabels) throws IOException {
        if (normalizedLabels == null || normalizedLabels.isEmpty()) {
            return List.of();
        }
        String sql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units WHERE namespace = ? AND normalized_label = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            Array labelsArr = connection.createArrayOf("text", normalizedLabels.toArray(String[]::new));
            ps.setArray(2, labelsArr);
            return readUnits(ps);
        } catch (SQLException e) {
            throw new IOException("按标签批量查询 assoc_units 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryUnit> searchUnitsByCue(String normalizedCue, Collection<String> queryTerms, int limit) throws IOException {
        if ((normalizedCue == null || normalizedCue.isBlank()) && (queryTerms == null || queryTerms.isEmpty())) {
            return List.of();
        }
        Set<String> terms = new LinkedHashSet<>();
        if (normalizedCue != null && !normalizedCue.isBlank()) {
            terms.add(normalizedCue);
        }
        if (queryTerms != null) {
            for (String term : queryTerms) {
                if (term != null && term.length() >= 2) {
                    terms.add(term);
                }
            }
        }
        String cue = normalizedCue == null ? "" : normalizedCue;
        String sql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units "
                + "WHERE namespace = ? AND ("
                + "  normalized_label = ANY(?) "
                + "  OR (LENGTH(normalized_label) >= 2 AND similarity(normalized_label, ?) > 0.25)"
                + ") "
                + "ORDER BY (normalized_label = ANY(?)) DESC, "
                + "  similarity(normalized_label, ?) DESC, "
                + "  LENGTH(normalized_label) DESC "
                + "LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            Array termsArr = connection.createArrayOf("text", terms.toArray(String[]::new));
            ps.setString(1, namespace);
            ps.setArray(2, termsArr);
            ps.setString(3, cue);
            ps.setArray(4, termsArr);
            ps.setString(5, cue);
            ps.setInt(6, Math.max(1, limit));
            return readUnits(ps);
        } catch (SQLException e) {
            throw new IOException("按线索检索 assoc_units 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, MemoryUnit> findUnitsByIds(Collection<String> unitIds) throws IOException {
        if (unitIds == null || unitIds.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units WHERE namespace = ? AND id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, connection.createArrayOf("varchar", unitIds.toArray(String[]::new)));
            Map<String, MemoryUnit> result = new LinkedHashMap<>();
            for (MemoryUnit unit : readUnits(ps)) {
                result.put(unit.id(), unit);
            }
            return result;
        } catch (SQLException e) {
            throw new IOException("按 ID 查询 assoc_units 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Synapse> findSynapsesBetween(Collection<String> unitIds, String relationKind) throws IOException {
        if (unitIds == null || unitIds.size() < 2) {
            return List.of();
        }
        String kind = (relationKind == null || relationKind.isBlank()) ? Synapse.RELATION_CO_OCCUR : relationKind;
        String sql = "SELECT from_unit_id, to_unit_id, relation_kind, weight, co_count, last_strengthened_at "
                + "FROM assoc_synapses "
                + "WHERE namespace = ? AND relation_kind = ? AND from_unit_id = ANY(?) AND to_unit_id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            Array ids = connection.createArrayOf("varchar", unitIds.toArray(String[]::new));
            ps.setString(1, namespace);
            ps.setString(2, kind);
            ps.setArray(3, ids);
            ps.setArray(4, ids);
            return readSynapses(ps);
        } catch (SQLException e) {
            throw new IOException("查询 assoc_synapses 局部子图失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Synapse> findOutgoingSynapses(
            Collection<String> fromUnitIds,
            Set<String> relationKinds,
            double minWeight,
            int limitPerUnit
    ) throws IOException {
        if (fromUnitIds == null || fromUnitIds.isEmpty() || limitPerUnit <= 0) {
            return List.of();
        }
        boolean filterRelations = relationKinds != null && !relationKinds.isEmpty();
        String sql = "SELECT s.from_unit_id, s.to_unit_id, s.relation_kind, s.weight, s.co_count, s.last_strengthened_at "
                + "FROM unnest(?::varchar[]) AS src(uid) "
                + "CROSS JOIN LATERAL ("
                + "  SELECT from_unit_id, to_unit_id, relation_kind, weight, co_count, last_strengthened_at "
                + "  FROM assoc_synapses "
                + "  WHERE namespace = ? AND from_unit_id = src.uid AND weight >= ?"
                + (filterRelations ? " AND relation_kind = ANY(?)" : "")
                + "  ORDER BY weight DESC "
                + "  LIMIT ?"
                + ") s";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            int idx = 1;
            ps.setArray(idx++, connection.createArrayOf("varchar", fromUnitIds.toArray(String[]::new)));
            ps.setString(idx++, namespace);
            ps.setDouble(idx++, minWeight);
            if (filterRelations) {
                ps.setArray(idx++, connection.createArrayOf("varchar", relationKinds.toArray(String[]::new)));
            }
            ps.setInt(idx, limitPerUnit);
            return readSynapses(ps);
        } catch (SQLException e) {
            throw new IOException("扩散查询 assoc_synapses 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<ScoredEventId> scoreEngramsByUnits(Map<String, Double> unitActivations, int limit) throws IOException {
        if (unitActivations == null || unitActivations.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> unitIds = new ArrayList<>(unitActivations.size());
        Double[] acts = new Double[unitActivations.size()];
        int i = 0;
        for (Map.Entry<String, Double> entry : unitActivations.entrySet()) {
            unitIds.add(entry.getKey());
            acts[i++] = entry.getValue();
        }

        String sql = "SELECT p.event_id, "
                + "  SUM(u.act * p.strength) / GREATEST(p.engram_norm, 0.01) AS assoc_score, "
                + "  ARRAY_AGG(p.unit_id ORDER BY (u.act * p.strength) DESC) AS matched_units "
                + "FROM assoc_engram_postings p "
                + "JOIN unnest(?::varchar[], ?::double precision[]) AS u(unit_id, act) "
                + "  ON p.unit_id = u.unit_id "
                + "JOIN memory_events e "
                + "  ON e.id = p.event_id AND e.namespace = p.namespace "
                + "WHERE p.namespace = ? AND NOT e.deleted "
                + "GROUP BY p.event_id, p.engram_norm "
                + "ORDER BY assoc_score DESC "
                + "LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setArray(1, connection.createArrayOf("varchar", unitIds.toArray(String[]::new)));
            ps.setArray(2, connection.createArrayOf("float8", acts));
            ps.setString(3, namespace);
            ps.setInt(4, limit);
            List<ScoredEventId> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String eventId = rs.getString("event_id");
                    double score = rs.getDouble("assoc_score");
                    List<String> matched = readStringArray(rs.getArray("matched_units"));
                    results.add(new ScoredEventId(eventId, score, matched));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IOException("倒排聚合 assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void upsertIncremental(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                upsertUnits(connection, units);
                upsertSynapses(connection, synapses);
                upsertPostings(connection, postings);
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("增量写入 PostgreSQL 稀疏联想索引失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void deletePostingsForEvent(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        String sql = "DELETE FROM assoc_engram_postings WHERE namespace = ? AND event_id = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, eventId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("删除 assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void replaceAll(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement delPostings = connection.prepareStatement(
                        "DELETE FROM assoc_engram_postings WHERE namespace = ?");
                     PreparedStatement delSynapses = connection.prepareStatement(
                             "DELETE FROM assoc_synapses WHERE namespace = ?");
                     PreparedStatement delUnits = connection.prepareStatement(
                             "DELETE FROM assoc_units WHERE namespace = ?")) {
                    delPostings.setString(1, namespace);
                    delPostings.executeUpdate();
                    delSynapses.setString(1, namespace);
                    delSynapses.executeUpdate();
                    delUnits.setString(1, namespace);
                    delUnits.executeUpdate();
                }
                upsertUnits(connection, units);
                upsertSynapses(connection, synapses);
                upsertPostings(connection, postings);
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("重建 PostgreSQL 稀疏联想索引失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void touchActivatedUnits(Collection<String> unitIds, Instant activatedAt) throws IOException {
        if (unitIds == null || unitIds.isEmpty()) {
            return;
        }
        String sql = "UPDATE assoc_units "
                + "SET activation_count = activation_count + 1, "
                + "    stability = LEAST(0.999, stability + 0.002), "
                + "    last_activated_at = ? "
                + "WHERE namespace = ? AND id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(activatedAt));
            ps.setString(2, namespace);
            ps.setArray(3, connection.createArrayOf("varchar", unitIds.toArray(String[]::new)));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("更新 assoc_units 激活计数失败: " + e.getMessage(), e);
        }
    }

    @Override
    public com.jinjin.memory.domain.CompactionState loadCompactionState() throws IOException {
        String sql = "SELECT last_processed_learned_at, last_compacted_at, last_major_at, runs_count "
                + "FROM assoc_compaction_state WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return com.jinjin.memory.domain.CompactionState.empty();
                }
                Timestamp watermark = rs.getTimestamp("last_processed_learned_at");
                Timestamp lastCompacted = rs.getTimestamp("last_compacted_at");
                Timestamp lastMajor = rs.getTimestamp("last_major_at");
                return new com.jinjin.memory.domain.CompactionState(
                        watermark == null ? null : watermark.toInstant(),
                        lastCompacted == null ? null : lastCompacted.toInstant(),
                        lastMajor == null ? null : lastMajor.toInstant(),
                        rs.getLong("runs_count")
                );
            }
        } catch (SQLException e) {
            throw new IOException("读取 assoc_compaction_state 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void saveCompactionState(com.jinjin.memory.domain.CompactionState state) throws IOException {
        String sql = "INSERT INTO assoc_compaction_state "
                + "(namespace, last_processed_learned_at, last_compacted_at, last_major_at, runs_count) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace) DO UPDATE SET "
                + "  last_processed_learned_at = EXCLUDED.last_processed_learned_at, "
                + "  last_compacted_at = EXCLUDED.last_compacted_at, "
                + "  last_major_at = EXCLUDED.last_major_at, "
                + "  runs_count = EXCLUDED.runs_count";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setTimestamp(2, state.lastProcessedLearnedAt() == null ? null : Timestamp.from(state.lastProcessedLearnedAt()));
            ps.setTimestamp(3, Timestamp.from(state.lastCompactedAt() == null ? Instant.now() : state.lastCompactedAt()));
            ps.setTimestamp(4, state.lastMajorAt() == null ? null : Timestamp.from(state.lastMajorAt()));
            ps.setLong(5, state.runsCount());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("保存 assoc_compaction_state 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryUnit> loadAllUnits() throws IOException {
        String sql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            return readUnits(ps);
        } catch (SQLException e) {
            throw new IOException("加载全部 assoc_units 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Synapse> loadAllSynapses() throws IOException {
        String sql = "SELECT from_unit_id, to_unit_id, relation_kind, weight, co_count, last_strengthened_at "
                + "FROM assoc_synapses WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            return readSynapses(ps);
        } catch (SQLException e) {
            throw new IOException("加载全部 assoc_synapses 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, List<EngramPosting>> findPostingsByEventIds(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT unit_id, event_id, strength, engram_norm "
                + "FROM assoc_engram_postings "
                + "WHERE namespace = ? AND event_id = ANY(?) "
                + "ORDER BY event_id, strength DESC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, connection.createArrayOf("varchar", eventIds.toArray(String[]::new)));
            Map<String, List<EngramPosting>> byEvent = new LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    EngramPosting posting = new EngramPosting(
                            rs.getString("unit_id"),
                            rs.getString("event_id"),
                            rs.getDouble("strength"),
                            rs.getDouble("engram_norm")
                    );
                    byEvent.computeIfAbsent(posting.eventId(), ignored -> new ArrayList<>()).add(posting);
                }
            }
            return byEvent;
        } catch (SQLException e) {
            throw new IOException("按事件 ID 查询 assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int pruneDeletedEventPostings(Set<String> activeEventIds) throws IOException {
        String sql = "DELETE FROM assoc_engram_postings p "
                + "WHERE p.namespace = ? AND NOT EXISTS ("
                + "  SELECT 1 FROM memory_events e "
                + "  WHERE e.id = p.event_id AND e.namespace = p.namespace AND NOT e.deleted"
                + ")";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("清理已删除事件的 assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int pruneHubAndWeakSynapses(Set<String> hubUnitIds, double minWeight, int maxOutgoingPerUnit) throws IOException {
        int removed = 0;
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                if (hubUnitIds != null && !hubUnitIds.isEmpty()) {
                    String hubSql = "DELETE FROM assoc_synapses "
                            + "WHERE namespace = ? AND (from_unit_id = ANY(?) OR to_unit_id = ANY(?))";
                    try (PreparedStatement ps = connection.prepareStatement(hubSql)) {
                        Array hubs = connection.createArrayOf("varchar", hubUnitIds.toArray(String[]::new));
                        ps.setString(1, namespace);
                        ps.setArray(2, hubs);
                        ps.setArray(3, hubs);
                        removed += ps.executeUpdate();
                    }
                }
                if (minWeight > 0.0) {
                    String weakSql = "DELETE FROM assoc_synapses WHERE namespace = ? AND weight < ?";
                    try (PreparedStatement ps = connection.prepareStatement(weakSql)) {
                        ps.setString(1, namespace);
                        ps.setDouble(2, minWeight);
                        removed += ps.executeUpdate();
                    }
                }
                if (maxOutgoingPerUnit > 0) {
                    String capSql = "WITH ranked AS ("
                            + "  SELECT from_unit_id, to_unit_id, relation_kind, "
                            + "         ROW_NUMBER() OVER (PARTITION BY from_unit_id, relation_kind ORDER BY weight DESC, co_count DESC) AS rn "
                            + "  FROM assoc_synapses WHERE namespace = ?"
                            + ") "
                            + "DELETE FROM assoc_synapses s USING ranked r "
                            + "WHERE s.namespace = ? AND s.from_unit_id = r.from_unit_id "
                            + "  AND s.to_unit_id = r.to_unit_id AND s.relation_kind = r.relation_kind "
                            + "  AND r.rn > ?";
                    try (PreparedStatement ps = connection.prepareStatement(capSql)) {
                        ps.setString(1, namespace);
                        ps.setString(2, namespace);
                        ps.setInt(3, maxOutgoingPerUnit);
                        removed += ps.executeUpdate();
                    }
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("修剪 Hub/弱突触失败: " + e.getMessage(), e);
        }
        return removed;
    }

    @Override
    public boolean compactStorage() throws IOException {
        String sql = "UPDATE assoc_units u "
                + "SET degree = COALESCE(("
                + "  SELECT COUNT(*) FROM assoc_synapses s "
                + "  WHERE s.namespace = u.namespace AND s.from_unit_id = u.id"
                + "), 0) "
                + "WHERE u.namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.executeUpdate();
            return true;
        } catch (SQLException e) {
            throw new IOException("更新 assoc_units 出度统计失败: " + e.getMessage(), e);
        }
    }

    private void upsertUnits(Connection connection, List<MemoryUnit> units) throws SQLException {
        if (units == null || units.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO assoc_units "
                + "(id, namespace, unit_type, label, normalized_label, doc_freq, activation_count, stability, created_at, last_activated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, normalized_label) DO UPDATE SET "
                + "  unit_type = EXCLUDED.unit_type, "
                + "  doc_freq = EXCLUDED.doc_freq, "
                + "  activation_count = GREATEST(assoc_units.activation_count, EXCLUDED.activation_count), "
                + "  stability = EXCLUDED.stability, "
                + "  last_activated_at = EXCLUDED.last_activated_at";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (MemoryUnit unit : units) {
                ps.setString(1, unit.id());
                ps.setString(2, namespace);
                ps.setString(3, unit.type().name());
                ps.setString(4, unit.label());
                ps.setString(5, TextNormalizer.normalize(unit.label()));
                ps.setLong(6, unit.occurrenceCount());
                ps.setLong(7, unit.activationCount());
                ps.setDouble(8, unit.stability());
                ps.setTimestamp(9, Timestamp.from(unit.createdAt()));
                ps.setTimestamp(10, Timestamp.from(unit.lastActivatedAt()));
                ps.addBatch();
                if (++count % BATCH_SIZE == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private void upsertSynapses(Connection connection, List<Synapse> synapses) throws SQLException {
        if (synapses == null || synapses.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO assoc_synapses "
                + "(namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, from_unit_id, to_unit_id, relation_kind) DO UPDATE SET "
                + "  co_count = EXCLUDED.co_count, "
                + "  weight = EXCLUDED.weight, "
                + "  last_strengthened_at = EXCLUDED.last_strengthened_at";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (Synapse synapse : synapses) {
                ps.setString(1, namespace);
                ps.setString(2, synapse.fromUnitId());
                ps.setString(3, synapse.toUnitId());
                ps.setString(4, synapse.relationKind());
                ps.setLong(5, synapse.coActivationCount());
                ps.setDouble(6, synapse.weight());
                ps.setTimestamp(7, Timestamp.from(synapse.lastStrengthenedAt()));
                ps.addBatch();
                if (++count % BATCH_SIZE == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private void upsertPostings(Connection connection, List<EngramPosting> postings) throws SQLException {
        if (postings == null || postings.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO assoc_engram_postings "
                + "(namespace, unit_id, event_id, strength, engram_norm) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, unit_id, event_id) DO UPDATE SET "
                + "  strength = EXCLUDED.strength, "
                + "  engram_norm = EXCLUDED.engram_norm";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int count = 0;
            for (EngramPosting posting : postings) {
                ps.setString(1, namespace);
                ps.setString(2, posting.unitId());
                ps.setString(3, posting.eventId());
                ps.setDouble(4, posting.strength());
                ps.setDouble(5, posting.engramNorm());
                ps.addBatch();
                if (++count % BATCH_SIZE == 0) {
                    ps.executeBatch();
                }
            }
            ps.executeBatch();
        }
    }

    private List<MemoryUnit> readUnits(PreparedStatement ps) throws SQLException {
        List<MemoryUnit> units = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                units.add(new MemoryUnit(
                        rs.getString("id"),
                        MemoryUnitType.valueOf(rs.getString("unit_type")),
                        rs.getString("label"),
                        rs.getLong("doc_freq"),
                        rs.getLong("activation_count"),
                        rs.getDouble("stability"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("last_activated_at").toInstant()
                ));
            }
        }
        return units;
    }

    private List<Synapse> readSynapses(PreparedStatement ps) throws SQLException {
        List<Synapse> synapses = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                synapses.add(new Synapse(
                        rs.getString("from_unit_id"),
                        rs.getString("to_unit_id"),
                        rs.getString("relation_kind"),
                        rs.getDouble("weight"),
                        rs.getLong("co_count"),
                        rs.getTimestamp("last_strengthened_at").toInstant()
                ));
            }
        }
        return synapses;
    }

    private List<String> readStringArray(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object raw = array.getArray();
        if (!(raw instanceof String[] strings)) {
            return List.of();
        }
        return List.of(strings);
    }
}
