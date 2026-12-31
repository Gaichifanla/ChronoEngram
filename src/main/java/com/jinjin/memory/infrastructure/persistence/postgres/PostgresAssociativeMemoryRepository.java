package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.AssociativeMemoryStats;
import com.jinjin.memory.domain.CompactionState;
import com.jinjin.memory.domain.MemoryScope;
import com.jinjin.memory.domain.MemoryUnit;
import com.jinjin.memory.domain.MemoryUnitType;
import com.jinjin.memory.domain.Synapse;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring;
import com.jinjin.memory.infrastructure.associative.AssociativeScoring.DirectedEdge;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PostgreSQL 16 native implementation of {@link AssociativeMemoryRepository}.
 * Uses B-Tree, pg_trgm GIN, single-round-trip WITH RECURSIVE + LATERAL spreading,
 * inverted Unit -> Event postings, and lightweight metadata caching so both writes
 * and multi-hop spreading recall scale without full-table scans.
 */
public class PostgresAssociativeMemoryRepository implements AssociativeMemoryRepository {
    private static final long COUNT_CACHE_TTL_MS = 5_000L;
    private static final int MAX_UNIT_CACHE_SIZE = 8_192;

    private final DataSource dataSource;
    private final String namespace;
    private final String eventNamespace;
    private final String userId;
    private final String agentId;
    private final ConcurrentHashMap<String, MemoryUnit> unitByIdCache = new ConcurrentHashMap<>();
    private volatile long cachedEngramCount = -1L;
    private volatile long countCachedAtMs = 0L;

    public PostgresAssociativeMemoryRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.scope());
    }

    public PostgresAssociativeMemoryRepository(DataSource dataSource, MemoryScope scope) {
        this.dataSource = dataSource;
        this.namespace = scope.derivedNamespace();
        this.eventNamespace = scope.namespace();
        this.userId = scope.userId();
        this.agentId = scope.agentId();
    }

    @Override
    public long countEngrams() throws IOException {
        long nowMs = System.currentTimeMillis();
        long cached = cachedEngramCount;
        if (cached >= 0 && (nowMs - countCachedAtMs) < COUNT_CACHE_TTL_MS) {
            return cached;
        }
        // 1. O(1) primary-key lookup on assoc_compaction_state.engram_count (avoids scanning 100M+ postings)
        String fastSql = "SELECT engram_count FROM assoc_compaction_state WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement ps = connection.prepareStatement(fastSql)) {
                ps.setString(1, namespace);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long fastCount = rs.getLong(1);
                        if (fastCount > 0) {
                            cachedEngramCount = fastCount;
                            countCachedAtMs = nowMs;
                            return fastCount;
                        }
                    }
                }
            }
            // 2. Fallback when counter is uninitialized: check if postings exist, using compact event count
            String fallbackSql = "SELECT CASE WHEN EXISTS (SELECT 1 FROM assoc_engram_postings WHERE namespace = ?) "
                    + "THEN (SELECT COUNT(*) FROM memory_events WHERE namespace = ? AND NOT deleted) ELSE 0 END";
            try (PreparedStatement ps = connection.prepareStatement(fallbackSql)) {
                ps.setString(1, namespace);
                ps.setString(2, namespace);
                try (ResultSet rs = ps.executeQuery()) {
                    long count = rs.next() ? rs.getLong(1) : 0L;
                    cachedEngramCount = count;
                    countCachedAtMs = nowMs;
                    return count;
                }
            }
        } catch (SQLException e) {
            throw new IOException("统计 PostgreSQL assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    private void adjustEngramCount(Connection connection, long delta) throws SQLException {
        if (delta == 0) {
            return;
        }
        String sql = "INSERT INTO assoc_compaction_state (namespace, last_compacted_at, runs_count, engram_count) "
                + "VALUES (?, NOW(), 0, GREATEST(0, ?)) "
                + "ON CONFLICT (namespace) DO UPDATE SET "
                + "  engram_count = GREATEST(0, assoc_compaction_state.engram_count + ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setLong(2, delta);
            ps.setLong(3, delta);
            ps.executeUpdate();
        }
    }

    private void setEngramCount(Connection connection, long exactCount) throws SQLException {
        String sql = "INSERT INTO assoc_compaction_state (namespace, last_compacted_at, runs_count, engram_count) "
                + "VALUES (?, NOW(), 0, GREATEST(0, ?)) "
                + "ON CONFLICT (namespace) DO UPDATE SET "
                + "  engram_count = GREATEST(0, EXCLUDED.engram_count)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setLong(2, exactCount);
            ps.executeUpdate();
        }
    }

    private void invalidateCountCache() {
        cachedEngramCount = -1L;
        countCachedAtMs = 0L;
    }

    private void cacheUnit(MemoryUnit unit) {
        if (unit == null) {
            return;
        }
        if (unitByIdCache.size() >= MAX_UNIT_CACHE_SIZE) {
            unitByIdCache.clear();
        }
        unitByIdCache.put(unit.id(), unit);
    }

    @Override
    public AssociativeMemoryStats stats() throws IOException {
        long engrams = countEngrams();
        String sql = "SELECT "
                + "(SELECT COUNT(*) FROM assoc_units WHERE namespace = ?) AS units_cnt, "
                + "(SELECT COUNT(*) FROM assoc_synapses WHERE namespace = ?) AS synapses_cnt";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, namespace);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new AssociativeMemoryStats(
                            rs.getLong("units_cnt"),
                            rs.getLong("synapses_cnt"),
                            engrams
                    );
                }
                return new AssociativeMemoryStats(0, 0, engrams);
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
            List<MemoryUnit> units = readUnits(ps);
            units.forEach(this::cacheUnit);
            return units;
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
        int effectiveLimit = Math.max(1, limit);

        // 1. Fast indexed B-Tree lookup on (namespace, normalized_label)
        String exactSql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units "
                + "WHERE namespace = ? AND normalized_label = ANY(?) "
                + "ORDER BY LENGTH(normalized_label) DESC, doc_freq ASC "
                + "LIMIT ?";
        try (Connection connection = dataSource.getConnection()) {
            if (!terms.isEmpty()) {
                try (PreparedStatement ps = connection.prepareStatement(exactSql)) {
                    Array termsArr = connection.createArrayOf("text", terms.toArray(String[]::new));
                    ps.setString(1, namespace);
                    ps.setArray(2, termsArr);
                    ps.setInt(3, effectiveLimit);
                    List<MemoryUnit> exactHits = readUnits(ps);
                    if (!exactHits.isEmpty()) {
                        exactHits.forEach(this::cacheUnit);
                        return exactHits;
                    }
                }
            }
            // 2. Fallback to GIN pg_trgm index (% and LIKE ANY) only when exact term lookup found no seeds
            if (cue.length() < 2 && terms.isEmpty()) {
                return List.of();
            }
            List<String> likePatterns = terms.stream()
                    .filter(t -> t.length() >= 2 && t.length() <= 8)
                    .limit(8)
                    .map(t -> "%" + t + "%")
                    .toList();
            String fuzzySql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                    + "FROM assoc_units "
                    + "WHERE namespace = ? AND LENGTH(normalized_label) >= 2 "
                    + "  AND (normalized_label % ? OR normalized_label LIKE ANY(?)) "
                    + "ORDER BY similarity(normalized_label, ?) DESC, LENGTH(normalized_label) ASC "
                    + "LIMIT ?";
            try (PreparedStatement ps = connection.prepareStatement(fuzzySql)) {
                ps.setString(1, namespace);
                ps.setString(2, cue);
                ps.setArray(3, PostgresJdbc.toTextArray(connection, likePatterns));
                ps.setString(4, cue);
                ps.setInt(5, effectiveLimit);
                List<MemoryUnit> fuzzyHits = readUnits(ps);
                fuzzyHits.forEach(this::cacheUnit);
                return fuzzyHits;
            }
        } catch (SQLException e) {
            throw new IOException("按线索检索 assoc_units 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, MemoryUnit> findUnitsByIds(Collection<String> unitIds) throws IOException {
        if (unitIds == null || unitIds.isEmpty()) {
            return Map.of();
        }
        Map<String, MemoryUnit> result = new LinkedHashMap<>();
        List<String> misses = new ArrayList<>();
        for (String id : unitIds) {
            MemoryUnit cached = unitByIdCache.get(id);
            if (cached != null) {
                result.put(id, cached);
            } else {
                misses.add(id);
            }
        }
        if (misses.isEmpty()) {
            return result;
        }
        String sql = "SELECT id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at "
                + "FROM assoc_units WHERE namespace = ? AND id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, connection.createArrayOf("varchar", misses.toArray(String[]::new)));
            for (MemoryUnit unit : readUnits(ps)) {
                cacheUnit(unit);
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

        String sql = "SELECT po.event_id, "
                + "  SUM(u.act * po.strength) / GREATEST(po.engram_norm, 0.01::double precision) AS assoc_score, "
                + "  ARRAY_AGG(po.unit_id ORDER BY (u.act * po.strength) DESC) AS matched_units "
                + "FROM unnest(?::varchar[], ?::double precision[]) AS u(unit_id, act) "
                + "CROSS JOIN LATERAL ("
                + "  SELECT p.event_id, p.unit_id, p.strength, p.engram_norm "
                + "  FROM assoc_engram_postings p "
                + "  WHERE p.namespace = ? AND p.unit_id = u.unit_id "
                + "  ORDER BY p.strength DESC, p.created_at DESC "
                + "  LIMIT 500"
                + ") po "
                + "JOIN memory_events e "
                + "  ON e.id = po.event_id AND e.namespace = ? AND e.user_id = ? AND e.agent_id = ? "
                + "WHERE NOT e.deleted "
                + "GROUP BY po.event_id, po.engram_norm "
                + "ORDER BY assoc_score DESC "
                + "LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setArray(1, connection.createArrayOf("varchar", unitIds.toArray(String[]::new)));
            ps.setArray(2, connection.createArrayOf("float8", acts));
            ps.setString(3, namespace);
            ps.setString(4, eventNamespace);
            ps.setString(5, userId);
            ps.setString(6, agentId);
            ps.setInt(7, limit);
            List<ScoredEventId> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String eventId = rs.getString("event_id");
                    double score = rs.getDouble("assoc_score");
                    List<String> matched = PostgresJdbc.fromStringArray(rs.getArray("matched_units"));
                    results.add(new ScoredEventId(eventId, score, matched));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IOException("倒排聚合 assoc_engram_postings 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<List<ScoredEventId>> spreadAndScoreBySeeds(SpreadQuery query) throws IOException {
        if (query == null || !query.hasSeeds() || query.resultLimit() <= 0) {
            return Optional.of(List.of());
        }
        String sql = buildRecursiveSpreadSql(query.hasRelationFilter());

        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            bindRecursiveSpreadParams(connection, ps, query);
            List<ScoredEventId> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String eventId = rs.getString("event_id");
                    double score = rs.getDouble("assoc_score");
                    List<String> matched = PostgresJdbc.fromStringArray(rs.getArray("matched_units"));
                    results.add(new ScoredEventId(eventId, score, matched));
                }
            }
            return Optional.of(results);
        } catch (SQLException e) {
            throw new IOException("PostgreSQL 单条递归 CTE 稀疏扩散查询失败: " + e.getMessage(), e);
        }
    }

    private void bindRecursiveSpreadParams(
            Connection connection,
            PreparedStatement ps,
            SpreadQuery query
    ) throws SQLException {
        Map<String, Double> seedActivations = query.seedActivations();
        List<String> seedIds = new ArrayList<>(seedActivations.size());
        Double[] seedActs = new Double[seedActivations.size()];
        int idx = 0;
        for (Map.Entry<String, Double> entry : seedActivations.entrySet()) {
            seedIds.add(entry.getKey());
            seedActs[idx++] = entry.getValue();
        }
        long effectiveTotal = Math.max(1L, query.totalDocs());
        double nDocs = Math.max(2L, effectiveTotal);

        int p = 1;
        ps.setString(p++, namespace);
        ps.setString(p++, eventNamespace);
        ps.setString(p++, userId);
        ps.setString(p++, agentId);
        ps.setLong(p++, effectiveTotal);
        ps.setDouble(p++, nDocs);
        ps.setDouble(p++, query.spreadFactor());
        ps.setDouble(p++, query.selfDecay());
        ps.setInt(p++, Math.max(0, query.maxHops()));
        ps.setDouble(p++, query.minSynapseWeight());
        ps.setDouble(p++, query.minPropagation());
        ps.setArray(p++, PostgresJdbc.toVarcharArray(connection, seedIds));
        ps.setArray(p++, connection.createArrayOf("float8", seedActs));
        if (query.hasRelationFilter()) {
            ps.setArray(p++, PostgresJdbc.toVarcharArray(connection, query.relationKinds()));
        }
        ps.setInt(p++, Math.max(1, query.limitPerUnit()));
        ps.setInt(p++, Math.max(1, query.activeUnitLimit()));
        ps.setInt(p++, Math.max(50, query.postingCapPerUnit()));
        ps.setInt(p, Math.max(1, query.resultLimit()));
    }

    private static String sqlIdfExpr(String docFreqCol, String totalDocsExpr, String nDocsExpr) {
        return "GREATEST(0.15::double precision, LEAST(1.0::double precision, "
                + "LN(1.0::double precision + (" + nDocsExpr + " + 1.0) / (GREATEST(1::bigint, LEAST("
                + docFreqCol + ", " + totalDocsExpr + "))::double precision + 1.0)) "
                + "/ LN(1.0::double precision + (" + nDocsExpr + " + 2.0) / 2.0)))";
    }

    private static String sqlHubFrequencyExpr(String docFreqCol, String totalDocsExpr) {
        return "(" + totalDocsExpr + " >= " + AssociativeScoring.HUB_MIN_CORPUS_DOCS
                + " AND " + docFreqCol + " >= " + AssociativeScoring.HUB_MIN_DOC_FREQ
                + " AND (" + docFreqCol + "::double precision / GREATEST(1::bigint, "
                + totalDocsExpr + ")::double precision) > " + AssociativeScoring.HUB_MAX_CORPUS_RATIO + ")";
    }

    /**
     * Builds the single-round-trip PostgreSQL 16 WITH RECURSIVE + bounded LATERAL spreading and inverted posting SQL.
     * Both synapse traversal and inverted posting reads are strictly capped per unit so query latency stays
     * O(activeUnitLimit * postingCapPerUnit) even at 10M+ events with Zipfian hot domain terms.
     */
    static String buildRecursiveSpreadSql(boolean filterRelations) {
        String relationPredicate = filterRelations ? " AND s.relation_kind = ANY(?)" : "";
        String idfExpr = sqlIdfExpr("u.doc_freq", "p.total_docs", "p.n_docs");
        String typeCondExpr = "(CASE u.unit_type "
                + "WHEN 'ENTITY' THEN 1.0::double precision "
                + "WHEN 'CONCEPT' THEN 0.95::double precision "
                + "WHEN 'FEATURE' THEN 0.45::double precision "
                + "WHEN 'THEME' THEN 0.40::double precision "
                + "ELSE 0.0::double precision END)";
        String stepActExpr = "(sp.act * e.weight * p.spread_factor * " + idfExpr + " * " + typeCondExpr + ")";
        return "WITH RECURSIVE "
                + "params AS MATERIALIZED ("
                + "  SELECT "
                + "    ?::varchar AS ns, "
                + "    ?::varchar AS event_ns, "
                + "    ?::varchar AS user_id, "
                + "    ?::varchar AS agent_id, "
                + "    ?::bigint AS total_docs, "
                + "    ?::double precision AS n_docs, "
                + "    ?::double precision AS spread_factor, "
                + "    ?::double precision AS self_decay, "
                + "    ?::integer AS max_hops, "
                + "    ?::double precision AS min_weight, "
                + "    ?::double precision AS min_prop"
                + "), "
                + "seed(unit_id, act) AS ("
                + "  SELECT unit_id, act FROM unnest(?::varchar[], ?::double precision[]) AS t(unit_id, act)"
                + "), "
                + "spread(unit_id, prev_unit_id, hop, act) AS ("
                + "  SELECT s.unit_id, ''::varchar, 0, s.act FROM seed s "
                + "  UNION ALL "
                + "  SELECT "
                + "    e.to_unit_id, "
                + "    sp.unit_id, "
                + "    sp.hop + 1, "
                + "    " + stepActExpr + " "
                + "  FROM spread sp "
                + "  CROSS JOIN params p "
                + "  JOIN assoc_units src_u "
                + "    ON sp.hop < p.max_hops "
                + "   AND src_u.namespace = p.ns "
                + "   AND src_u.id = sp.unit_id "
                + "   AND src_u.unit_type <> 'SCHEMA' "
                + "   AND NOT " + sqlHubFrequencyExpr("src_u.doc_freq", "p.total_docs") + " "
                + "  CROSS JOIN LATERAL ("
                + "    SELECT s.to_unit_id, s.weight "
                + "    FROM assoc_synapses s "
                + "    WHERE s.namespace = p.ns AND s.from_unit_id = sp.unit_id AND s.weight >= p.min_weight"
                + relationPredicate + " "
                + "    ORDER BY s.weight DESC "
                + "    LIMIT ?"
                + "  ) e "
                + "  JOIN assoc_units u ON u.namespace = p.ns AND u.id = e.to_unit_id "
                + "  WHERE e.to_unit_id <> sp.prev_unit_id "
                + "    AND u.unit_type <> 'SCHEMA' "
                + "    AND NOT " + sqlHubFrequencyExpr("u.doc_freq", "p.total_docs") + " "
                + "    AND " + stepActExpr + " >= p.min_prop"
                + "), "
                + "activated AS ("
                + "  SELECT "
                + "    sp.unit_id, "
                + "    LEAST(1.5::double precision, SUM(sp.act * POWER(p.self_decay, (p.max_hops - sp.hop)::double precision))) AS final_act "
                + "  FROM spread sp "
                + "  CROSS JOIN params p "
                + "  GROUP BY sp.unit_id "
                + "  ORDER BY final_act DESC "
                + "  LIMIT ?"
                + ") "
                + "SELECT "
                + "  po.event_id, "
                + "  SUM(a.final_act * po.strength) / GREATEST(po.engram_norm, 0.01::double precision) AS assoc_score, "
                + "  ARRAY_AGG(po.unit_id ORDER BY (a.final_act * po.strength) DESC) AS matched_units "
                + "FROM activated a "
                + "CROSS JOIN params p "
                + "CROSS JOIN LATERAL ("
                + "  SELECT p2.event_id, p2.unit_id, p2.strength, p2.engram_norm "
                + "  FROM assoc_engram_postings p2 "
                + "  WHERE p2.namespace = p.ns AND p2.unit_id = a.unit_id "
                + "  ORDER BY p2.strength DESC, p2.created_at DESC "
                + "  LIMIT ?"
                + ") po "
                + "JOIN memory_events ev ON ev.id = po.event_id AND ev.namespace = p.event_ns "
                + "  AND ev.user_id = p.user_id AND ev.agent_id = p.agent_id "
                + "WHERE NOT ev.deleted "
                + "GROUP BY po.event_id, po.engram_norm "
                + "ORDER BY assoc_score DESC "
                + "LIMIT ?";
    }

    @Override
    public void upsertIncremental(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        PostgresJdbc.inTransactionVoid(dataSource, "增量写入 PostgreSQL 稀疏联想索引失败", connection -> {
            upsertUnits(connection, units);
            upsertSynapses(connection, synapses);
            upsertPostings(connection, postings);
            if (postings != null && !postings.isEmpty()) {
                Map<String, Integer> expectedCounts = countPostingsPerEvent(postings);
                int claimed = insertIndexedEventMarkers(connection, expectedCounts);
                if (claimed > 0) {
                    adjustEngramCount(connection, claimed);
                }
            }
        });
        if (units != null) {
            units.forEach(this::cacheUnit);
        }
        if (postings != null && !postings.isEmpty()) {
            invalidateCountCache();
        }
    }

    @Override
    public boolean upsertIncrementalForEvent(
            String eventId,
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return false;
        }
        int expectedPostings = postings == null
                ? 0
                : (int) postings.stream().map(EngramPosting::unitId).distinct().count();
        List<MemoryUnit> committedUnits = new ArrayList<>();
        boolean changed = PostgresJdbc.inTransaction(dataSource, "原子增量写入 PostgreSQL 稀疏联想索引失败", connection -> {
            // 1. Acquire FOR SHARE row lock on memory_events and reject if deleted or missing (prevents P0-2 resurrection)
            if (!lockActiveEventForShare(connection, eventId)) {
                return false;
            }
            // 2. Atomically claim (namespace, event_id) across all JVMs/processes (prevents P0-1 double-counting)
            boolean wonClaim = claimEventIndexing(connection, eventId, Math.max(1, expectedPostings));
            if (wonClaim) {
                Map<String, String> resolvedUnitIds = upsertUnitsAtomicIncrement(connection, units, committedUnits);
                List<Synapse> remappedSynapses = remapSynapses(synapses, resolvedUnitIds);
                List<EngramPosting> remappedPostings = remapPostings(postings, resolvedUnitIds);

                upsertSynapsesAtomicIncrement(connection, remappedSynapses);
                upsertPostings(connection, remappedPostings);
                adjustEngramCount(connection, 1L);
                return true;
            }

            // 3. Claim already existed: repair missing/partial postings without double-counting doc_freq/co_count/engram_count
            int actualPostings = countPostingsForEvent(connection, eventId);
            if (expectedPostings == 0 || actualPostings >= expectedPostings) {
                return false;
            }
            Map<String, String> resolvedUnitIds = ensureUnitsWithoutIncrement(connection, units, committedUnits);
            List<EngramPosting> remappedPostings = remapPostings(postings, resolvedUnitIds);
            upsertPostings(connection, remappedPostings);
            return true;
        });
        if (changed) {
            committedUnits.forEach(this::cacheUnit);
            invalidateCountCache();
        }
        return changed;
    }

    @Override
    public boolean hasEngram(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return false;
        }
        // Require BOTH claim marker AND full expected posting count so partial posting corruption is detected
        String sql = "SELECT 1 FROM assoc_indexed_events i "
                + "WHERE i.namespace = ? AND i.event_id = ? "
                + "AND ("
                + "  SELECT COUNT(*) FROM assoc_engram_postings p "
                + "  WHERE p.namespace = i.namespace AND p.event_id = i.event_id"
                + ") >= i.expected_posting_count "
                + "LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IOException("检查 assoc_indexed_events 与倒排完整性失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> findClaimedEventsMissingPostings(int limit) throws IOException {
        int safeLimit = Math.max(1, limit);
        String sql = "SELECT i.event_id "
                + "FROM assoc_indexed_events i "
                + "JOIN memory_events e ON e.id = i.event_id "
                + "  AND e.namespace = ? AND e.user_id = ? AND e.agent_id = ? "
                + "WHERE i.namespace = ? AND NOT e.deleted "
                + "  AND ("
                + "    SELECT COUNT(*) FROM assoc_engram_postings p "
                + "    WHERE p.namespace = i.namespace AND p.event_id = i.event_id"
                + "  ) < i.expected_posting_count "
                + "LIMIT ?";
        List<String> broken = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, namespace);
            ps.setInt(5, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    broken.add(rs.getString("event_id"));
                }
            }
            return broken;
        } catch (SQLException e) {
            throw new IOException("查询缺失或部分损坏倒排的已认领事件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void deletePostingsForEvent(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        boolean deletedAny = PostgresJdbc.inTransaction(dataSource, "删除 assoc_engram_postings 失败", connection -> {
            int deletedPostings;
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM assoc_engram_postings WHERE namespace = ? AND event_id = ?")) {
                ps.setString(1, namespace);
                ps.setString(2, eventId);
                deletedPostings = ps.executeUpdate();
            }
            int deletedMarker;
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM assoc_indexed_events WHERE namespace = ? AND event_id = ?")) {
                ps.setString(1, namespace);
                ps.setString(2, eventId);
                deletedMarker = ps.executeUpdate();
            }
            if (deletedPostings > 0 || deletedMarker > 0) {
                adjustEngramCount(connection, -1L);
                return true;
            }
            return false;
        });
        if (deletedAny) {
            invalidateCountCache();
        }
    }

    @Override
    public void replaceAll(
            List<MemoryUnit> units,
            List<Synapse> synapses,
            List<EngramPosting> postings
    ) throws IOException {
        List<MemoryUnit> committedUnits = new ArrayList<>();
        PostgresJdbc.inTransactionVoid(dataSource, "重建 PostgreSQL 稀疏联想索引失败", connection -> {
            // 1. Lock all active primary events in THIS MemoryScope FOR SHARE so rebuild NEVER resurrects
            //    events that were soft-deleted while the JVM snapshot was being built, and NEVER touches other scopes.
            Set<String> liveActiveIds = lockAllActiveEventIdsForShare(connection);

            List<EngramPosting> allPostings = postings == null ? List.of() : postings;
            List<EngramPosting> livePostings = allPostings.stream()
                    .filter(p -> liveActiveIds.contains(p.eventId()))
                    .toList();
            boolean anyDropped = livePostings.size() < allPostings.size();

            List<MemoryUnit> liveUnits;
            List<Synapse> liveSynapses;
            if (!anyDropped) {
                liveUnits = units == null ? List.of() : units;
                liveSynapses = synapses == null ? List.of() : synapses;
            } else {
                // Recompute exact doc_freq, co_count, directed weight, and Hub filtering from the live postings
                // so the committed index is mathematically identical to a clean rebuild over remaining active events.
                Map<String, Long> activeDocFreqByUnit = new LinkedHashMap<>();
                Map<String, List<String>> unitIdsByLiveEvent = new LinkedHashMap<>();
                for (EngramPosting p : livePostings) {
                    activeDocFreqByUnit.merge(p.unitId(), 1L, Long::sum);
                    unitIdsByLiveEvent.computeIfAbsent(p.eventId(), ignored -> new ArrayList<>()).add(p.unitId());
                }

                liveUnits = new ArrayList<>();
                Map<String, MemoryUnit> liveUnitById = new LinkedHashMap<>();
                if (units != null) {
                    for (MemoryUnit u : units) {
                        Long freq = activeDocFreqByUnit.get(u.id());
                        if (freq != null && freq > 0L) {
                            MemoryUnit adjusted = freq == u.occurrenceCount()
                                    ? u
                                    : new MemoryUnit(u.id(), u.type(), u.label(), freq, u.activationCount(),
                                    u.stability(), u.createdAt(), u.lastActivatedAt());
                            liveUnits.add(adjusted);
                            liveUnitById.put(adjusted.id(), adjusted);
                        }
                    }
                }

                long liveTotalDocs = Math.max(1L, unitIdsByLiveEvent.size());
                Instant now = Instant.now();
                Map<DirectedEdge, Long> coCounts = new HashMap<>();
                for (List<String> unitIds : unitIdsByLiveEvent.values()) {
                    List<String> filtered = unitIds.stream()
                            .distinct()
                            .filter(id -> {
                                MemoryUnit u = liveUnitById.get(id);
                                return u != null && !AssociativeScoring.isHub(u, liveTotalDocs);
                            })
                            .toList();
                    for (int i = 0; i < filtered.size(); i++) {
                        String fromId = filtered.get(i);
                        for (int j = 0; j < filtered.size(); j++) {
                            if (i != j) {
                                coCounts.merge(new DirectedEdge(fromId, filtered.get(j)), 1L, Long::sum);
                            }
                        }
                    }
                }
                List<Synapse> rawSynapses = new ArrayList<>(coCounts.size());
                for (Map.Entry<DirectedEdge, Long> entry : coCounts.entrySet()) {
                    DirectedEdge edge = entry.getKey();
                    MemoryUnit from = liveUnitById.get(edge.fromUnitId());
                    MemoryUnit to = liveUnitById.get(edge.toUnitId());
                    if (from == null || to == null) {
                        continue;
                    }
                    long coCount = entry.getValue();
                    double weight = AssociativeScoring.directedWeight(
                            coCount, from.occurrenceCount(), to.occurrenceCount(), liveTotalDocs
                    );
                    if (weight >= AssociativeScoring.DEFAULT_MIN_SYNAPSE_WEIGHT) {
                        rawSynapses.add(new Synapse(
                                from.id(), to.id(), Synapse.RELATION_CO_OCCUR, weight, coCount, now
                        ));
                    }
                }
                liveSynapses = AssociativeScoring.capOutgoingSynapses(
                        rawSynapses, AssociativeScoring.DEFAULT_MAX_OUTGOING_PER_UNIT
                );
            }

            try (PreparedStatement delMarkers = connection.prepareStatement(
                    "DELETE FROM assoc_indexed_events WHERE namespace = ?");
                 PreparedStatement delPostings = connection.prepareStatement(
                         "DELETE FROM assoc_engram_postings WHERE namespace = ?");
                 PreparedStatement delSynapses = connection.prepareStatement(
                         "DELETE FROM assoc_synapses WHERE namespace = ?");
                 PreparedStatement delUnits = connection.prepareStatement(
                         "DELETE FROM assoc_units WHERE namespace = ?")) {
                delMarkers.setString(1, namespace);
                delMarkers.executeUpdate();
                delPostings.setString(1, namespace);
                delPostings.executeUpdate();
                delSynapses.setString(1, namespace);
                delSynapses.executeUpdate();
                delUnits.setString(1, namespace);
                delUnits.executeUpdate();
            }
            upsertUnits(connection, liveUnits);
            upsertSynapses(connection, liveSynapses);
            upsertPostings(connection, livePostings);
            Map<String, Integer> expectedCounts = countPostingsPerEvent(livePostings);
            insertIndexedEventMarkers(connection, expectedCounts);
            setEngramCount(connection, expectedCounts.size());
            committedUnits.addAll(liveUnits);
        });
        unitByIdCache.clear();
        committedUnits.forEach(this::cacheUnit);
        invalidateCountCache();
    }

    @Override
    public void touchActivatedUnits(Collection<String> unitIds, Instant activatedAt) throws IOException {
        touchActivatedUnitCounts(AssociativeMemoryRepository.countUnitIds(unitIds), activatedAt);
    }

    @Override
    public void touchActivatedUnitCounts(Map<String, Long> unitDeltas, Instant activatedAt) throws IOException {
        if (unitDeltas == null || unitDeltas.isEmpty()) {
            return;
        }
        // Sort by unit_id to guarantee deterministic lock acquisition order across concurrent flushers (deadlock-free)
        List<Map.Entry<String, Long>> sorted = unitDeltas.entrySet().stream()
                .filter(e -> e.getKey() != null && e.getValue() != null && e.getValue() > 0L)
                .sorted(Map.Entry.comparingByKey())
                .toList();
        if (sorted.isEmpty()) {
            return;
        }
        String[] ids = new String[sorted.size()];
        Long[] deltas = new Long[sorted.size()];
        for (int i = 0; i < sorted.size(); i++) {
            ids[i] = sorted.get(i).getKey();
            deltas[i] = sorted.get(i).getValue();
        }
        String sql = "UPDATE assoc_units u "
                + "SET activation_count = u.activation_count + d.delta, "
                + "    stability = LEAST(0.999, u.stability + 0.002 * d.delta), "
                + "    last_activated_at = ? "
                + "FROM ("
                + "  SELECT unit_id, delta FROM unnest(?::varchar[], ?::bigint[]) AS t(unit_id, delta) ORDER BY unit_id"
                + ") d "
                + "WHERE u.namespace = ? AND u.id = d.unit_id";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(activatedAt));
            ps.setArray(2, connection.createArrayOf("varchar", ids));
            ps.setArray(3, connection.createArrayOf("int8", deltas));
            ps.setString(4, namespace);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("批量更新 assoc_units 激活计数失败: " + e.getMessage(), e);
        }
    }

    /**
     * Runs EXPLAIN (ANALYZE, BUFFERS) on the single-round-trip recursive CTE query for real PG 16 plan verification.
     */
    public List<String> explainRecursiveSpread(SpreadQuery query) throws IOException {
        if (query == null || !query.hasSeeds()) {
            return List.of("(no seeds resolved for EXPLAIN)");
        }
        String explainSql = "EXPLAIN (ANALYZE, BUFFERS) " + buildRecursiveSpreadSql(query.hasRelationFilter());

        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(explainSql)) {
            bindRecursiveSpreadParams(connection, ps, query);
            List<String> lines = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    lines.add(rs.getString(1));
                }
            }
            return lines;
        } catch (SQLException e) {
            throw new IOException("执行 PostgreSQL EXPLAIN ANALYZE 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public CompactionState loadCompactionState() throws IOException {
        String sql = "SELECT last_processed_learned_at, last_compacted_at, last_major_at, runs_count "
                + "FROM assoc_compaction_state WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return CompactionState.empty();
                }
                Timestamp watermark = rs.getTimestamp("last_processed_learned_at");
                Timestamp lastCompacted = rs.getTimestamp("last_compacted_at");
                Timestamp lastMajor = rs.getTimestamp("last_major_at");
                return new CompactionState(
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
    public void saveCompactionState(CompactionState state) throws IOException {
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
            ps.setArray(2, PostgresJdbc.toVarcharArray(connection, eventIds));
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
        int deleted = PostgresJdbc.inTransaction(dataSource, "清理已删除事件的 assoc_engram_postings 失败", connection -> {
            int count;
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM assoc_engram_postings p "
                            + "WHERE p.namespace = ? AND NOT EXISTS ("
                            + "  SELECT 1 FROM memory_events e "
                            + "  WHERE e.id = p.event_id AND e.namespace = ? AND e.user_id = ? AND e.agent_id = ? AND NOT e.deleted"
                            + ")")) {
                ps.setString(1, namespace);
                ps.setString(2, eventNamespace);
                ps.setString(3, userId);
                ps.setString(4, agentId);
                count = ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM assoc_indexed_events i "
                            + "WHERE i.namespace = ? AND NOT EXISTS ("
                            + "  SELECT 1 FROM memory_events e "
                            + "  WHERE e.id = i.event_id AND e.namespace = ? AND e.user_id = ? AND e.agent_id = ? AND NOT e.deleted"
                            + ")")) {
                ps.setString(1, namespace);
                ps.setString(2, eventNamespace);
                ps.setString(3, userId);
                ps.setString(4, agentId);
                ps.executeUpdate();
            }
            return count;
        });
        if (deleted > 0) {
            invalidateCountCache();
        }
        return deleted;
    }

    @Override
    public boolean supportsInPlaceMajorCompaction() {
        return true;
    }

    @Override
    public Set<String> findHubUnitIds(long totalDocs) throws IOException {
        long effectiveTotal = Math.max(1L, totalDocs);
        String sql = buildFindHubUnitIdsSql();
        Set<String> hubs = new LinkedHashSet<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setLong(2, effectiveTotal);
            ps.setLong(3, effectiveTotal);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    hubs.add(rs.getString("id"));
                }
            }
            return hubs;
        } catch (SQLException e) {
            throw new IOException("PostgreSQL SQL 筛选 Hub 单元失败: " + e.getMessage(), e);
        }
    }

    static String buildFindHubUnitIdsSql() {
        return "SELECT id FROM assoc_units "
                + "WHERE namespace = ? "
                + "  AND (unit_type = 'SCHEMA' OR " + sqlHubFrequencyExpr("doc_freq", "?::bigint") + ")";
    }

    @Override
    public Optional<Integer> recalibrateWeightsInPlace(
            long totalDocs,
            Set<String> hubUnitIds,
            double minPruneWeight
    ) throws IOException {
        boolean hasHubs = hubUnitIds != null && !hubUnitIds.isEmpty();
        String sql = buildRecalibrateWeightsSql(hasHubs);
        long effectiveTotal = Math.max(1L, totalDocs);
        double nDocs = Math.max(2L, effectiveTotal);
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            int p = 1;
            ps.setLong(p++, effectiveTotal);
            ps.setDouble(p++, nDocs);
            ps.setDouble(p++, minPruneWeight);
            ps.setString(p++, namespace);
            if (hasHubs) {
                Array hubs = PostgresJdbc.toVarcharArray(connection, hubUnitIds);
                ps.setArray(p++, hubs);
                ps.setArray(p, hubs);
            }
            return Optional.of(ps.executeUpdate());
        } catch (SQLException e) {
            throw new IOException("PostgreSQL 集合式全局突触权重重算失败: " + e.getMessage(), e);
        }
    }

    /**
     * Set-based PostgreSQL 16 global directed PMI * IDF synapse recalibration (zero JVM heap usage at 10M+ scale).
     */
    static String buildRecalibrateWeightsSql(boolean hasHubs) {
        String idfB = sqlIdfExpr("tu.doc_freq", "p.total_docs", "p.n_docs");
        String boostExpr = "CASE s.relation_kind "
                + "WHEN 'CORRECTION' THEN 1.15::double precision "
                + "WHEN 'TEMPORAL' THEN 0.85::double precision "
                + "ELSE 1.0::double precision END";
        String rawWeight = "GREATEST(0.02::double precision, LEAST(0.99::double precision, "
                + "((s.co_count::double precision / (GREATEST(1::bigint, fu.doc_freq)::double precision + 0.8)) "
                + "* (0.25 + 0.75 * " + idfB + ")) * " + boostExpr + "))";
        String hubFilter = hasHubs
                ? " AND NOT (s.from_unit_id = ANY(?) OR s.to_unit_id = ANY(?))"
                : "";
        return "WITH params AS MATERIALIZED ("
                + "  SELECT ?::bigint AS total_docs, ?::double precision AS n_docs, ?::double precision AS min_prune"
                + ") "
                + "UPDATE assoc_synapses s "
                + "SET weight = " + rawWeight + " "
                + "FROM assoc_units fu, assoc_units tu, params p "
                + "WHERE s.namespace = ? "
                + "  AND fu.namespace = s.namespace AND fu.id = s.from_unit_id "
                + "  AND tu.namespace = s.namespace AND tu.id = s.to_unit_id"
                + hubFilter
                + "  AND " + rawWeight + " >= p.min_prune "
                + "  AND ABS(" + rawWeight + " - s.weight) >= 0.005";
    }

    @Override
    public int pruneHubAndWeakSynapses(Set<String> hubUnitIds, double minWeight, int maxOutgoingPerUnit) throws IOException {
        return PostgresJdbc.inTransaction(dataSource, "修剪 Hub/弱突触失败", connection -> {
            int removed = 0;
            if (hubUnitIds != null && !hubUnitIds.isEmpty()) {
                String hubSql = "DELETE FROM assoc_synapses "
                        + "WHERE namespace = ? AND (from_unit_id = ANY(?) OR to_unit_id = ANY(?))";
                try (PreparedStatement ps = connection.prepareStatement(hubSql)) {
                    Array hubs = PostgresJdbc.toVarcharArray(connection, hubUnitIds);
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
            return removed;
        });
    }

    @Override
    public boolean compactStorage() throws IOException {
        String degreeSql = "UPDATE assoc_units u "
                + "SET degree = COALESCE(("
                + "  SELECT COUNT(*) FROM assoc_synapses s "
                + "  WHERE s.namespace = u.namespace AND s.from_unit_id = u.id"
                + "), 0) "
                + "WHERE u.namespace = ?";
        String syncCountSql = "INSERT INTO assoc_compaction_state (namespace, last_compacted_at, runs_count, engram_count) "
                + "VALUES (?, NOW(), 0, (SELECT COUNT(*) FROM assoc_indexed_events i "
                + "JOIN memory_events e ON e.id = i.event_id AND e.namespace = ? AND e.user_id = ? AND e.agent_id = ? "
                + "WHERE i.namespace = ? AND NOT e.deleted)) "
                + "ON CONFLICT (namespace) DO UPDATE SET "
                + "  engram_count = EXCLUDED.engram_count";
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement ps = connection.prepareStatement(degreeSql)) {
                ps.setString(1, namespace);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(syncCountSql)) {
                ps.setString(1, namespace);
                ps.setString(2, eventNamespace);
                ps.setString(3, userId);
                ps.setString(4, agentId);
                ps.setString(5, namespace);
                ps.executeUpdate();
            }
            invalidateCountCache();
            return true;
        } catch (SQLException e) {
            throw new IOException("更新 assoc_units 出度统计失败: " + e.getMessage(), e);
        }
    }

    private boolean lockActiveEventForShare(Connection connection, String eventId) throws SQLException {
        String sql = "SELECT deleted FROM memory_events "
                + "WHERE namespace = ? AND user_id = ? AND agent_id = ? AND id = ? FOR SHARE";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && !rs.getBoolean("deleted");
            }
        }
    }

    private Set<String> lockAllActiveEventIdsForShare(Connection connection) throws SQLException {
        String sql = "SELECT id FROM memory_events "
                + "WHERE namespace = ? AND user_id = ? AND agent_id = ? AND NOT deleted "
                + "ORDER BY id ASC FOR SHARE";
        Set<String> active = new LinkedHashSet<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    active.add(rs.getString("id"));
                }
            }
        }
        return active;
    }

    private int countPostingsForEvent(Connection connection, String eventId) throws SQLException {
        String sql = "SELECT COUNT(*) FROM assoc_engram_postings WHERE namespace = ? AND event_id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private Map<String, String> ensureUnitsWithoutIncrement(
            Connection connection,
            List<MemoryUnit> units,
            List<MemoryUnit> committedOut
    ) throws SQLException {
        if (units == null || units.isEmpty()) {
            return Map.of();
        }
        List<MemoryUnit> sorted = units.stream()
                .sorted(Comparator.comparing(u -> TextNormalizer.normalize(u.label())))
                .toList();
        String sql = "INSERT INTO assoc_units "
                + "(id, namespace, unit_type, label, normalized_label, doc_freq, activation_count, stability, created_at, last_activated_at) "
                + "VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, normalized_label) DO UPDATE SET "
                + "  last_activated_at = GREATEST(assoc_units.last_activated_at, EXCLUDED.last_activated_at) "
                + "RETURNING id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at";
        Map<String, String> idMap = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (MemoryUnit unit : sorted) {
                ps.setString(1, unit.id());
                ps.setString(2, namespace);
                ps.setString(3, unit.type().name());
                ps.setString(4, unit.label());
                ps.setString(5, TextNormalizer.normalize(unit.label()));
                ps.setLong(6, unit.activationCount());
                ps.setDouble(7, unit.stability());
                ps.setTimestamp(8, Timestamp.from(unit.createdAt()));
                ps.setTimestamp(9, Timestamp.from(unit.lastActivatedAt()));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String canonicalId = rs.getString("id");
                        idMap.put(unit.id(), canonicalId);
                        committedOut.add(new MemoryUnit(
                                canonicalId,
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
            }
        }
        return idMap;
    }

    private boolean claimEventIndexing(Connection connection, String eventId, int expectedPostingCount) throws SQLException {
        String sql = "INSERT INTO assoc_indexed_events (namespace, event_id, expected_posting_count) VALUES (?, ?, ?) "
                + "ON CONFLICT (namespace, event_id) DO NOTHING RETURNING event_id";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, eventId);
            ps.setInt(3, Math.max(1, expectedPostingCount));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private int insertIndexedEventMarkers(Connection connection, Map<String, Integer> expectedCountsByEvent) throws SQLException {
        if (expectedCountsByEvent == null || expectedCountsByEvent.isEmpty()) {
            return 0;
        }
        int inserted = 0;
        String sql = "INSERT INTO assoc_indexed_events (namespace, event_id, expected_posting_count) VALUES (?, ?, ?) "
                + "ON CONFLICT (namespace, event_id) DO UPDATE SET "
                + "  expected_posting_count = GREATEST(assoc_indexed_events.expected_posting_count, EXCLUDED.expected_posting_count)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (Map.Entry<String, Integer> entry : expectedCountsByEvent.entrySet()) {
                ps.setString(1, namespace);
                ps.setString(2, entry.getKey());
                ps.setInt(3, Math.max(1, entry.getValue()));
                inserted += ps.executeUpdate();
            }
        }
        return inserted;
    }

    private static Map<String, Integer> countPostingsPerEvent(List<EngramPosting> postings) {
        if (postings == null || postings.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> unitsByEvent = new LinkedHashMap<>();
        for (EngramPosting p : postings) {
            unitsByEvent.computeIfAbsent(p.eventId(), ignored -> new LinkedHashSet<>()).add(p.unitId());
        }
        Map<String, Integer> counts = new LinkedHashMap<>(unitsByEvent.size());
        for (Map.Entry<String, Set<String>> entry : unitsByEvent.entrySet()) {
            counts.put(entry.getKey(), Math.max(1, entry.getValue().size()));
        }
        return counts;
    }

    private Map<String, String> upsertUnitsAtomicIncrement(
            Connection connection,
            List<MemoryUnit> units,
            List<MemoryUnit> committedOut
    ) throws SQLException {
        if (units == null || units.isEmpty()) {
            return Map.of();
        }
        List<MemoryUnit> sorted = units.stream()
                .sorted(Comparator.comparing(u -> TextNormalizer.normalize(u.label())))
                .toList();
        String sql = "INSERT INTO assoc_units "
                + "(id, namespace, unit_type, label, normalized_label, doc_freq, activation_count, stability, created_at, last_activated_at) "
                + "VALUES (?, ?, ?, ?, ?, 1, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, normalized_label) DO UPDATE SET "
                + "  unit_type = EXCLUDED.unit_type, "
                + "  doc_freq = assoc_units.doc_freq + 1, "
                + "  activation_count = GREATEST(assoc_units.activation_count, EXCLUDED.activation_count), "
                + "  stability = GREATEST(assoc_units.stability, EXCLUDED.stability), "
                + "  last_activated_at = GREATEST(assoc_units.last_activated_at, EXCLUDED.last_activated_at) "
                + "RETURNING id, unit_type, label, doc_freq, activation_count, stability, created_at, last_activated_at";
        Map<String, String> idMap = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (MemoryUnit unit : sorted) {
                ps.setString(1, unit.id());
                ps.setString(2, namespace);
                ps.setString(3, unit.type().name());
                ps.setString(4, unit.label());
                ps.setString(5, TextNormalizer.normalize(unit.label()));
                ps.setLong(6, unit.activationCount());
                ps.setDouble(7, unit.stability());
                ps.setTimestamp(8, Timestamp.from(unit.createdAt()));
                ps.setTimestamp(9, Timestamp.from(unit.lastActivatedAt()));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String canonicalId = rs.getString("id");
                        idMap.put(unit.id(), canonicalId);
                        committedOut.add(new MemoryUnit(
                                canonicalId,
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
            }
        }
        return idMap;
    }

    private void upsertSynapsesAtomicIncrement(Connection connection, List<Synapse> synapses) throws SQLException {
        if (synapses == null || synapses.isEmpty()) {
            return;
        }
        List<Synapse> sorted = synapses.stream()
                .sorted(Comparator.comparing(Synapse::fromUnitId)
                        .thenComparing(Synapse::toUnitId)
                        .thenComparing(Synapse::relationKind))
                .toList();
        String sql = "INSERT INTO assoc_synapses "
                + "(namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) "
                + "VALUES (?, ?, ?, ?, 1, ?, ?) "
                + "ON CONFLICT (namespace, from_unit_id, to_unit_id, relation_kind) DO UPDATE SET "
                + "  co_count = assoc_synapses.co_count + 1, "
                + "  weight = EXCLUDED.weight, "
                + "  last_strengthened_at = GREATEST(assoc_synapses.last_strengthened_at, EXCLUDED.last_strengthened_at)";
        PostgresJdbc.executeBatch(connection, sql, sorted, (conn, ps, synapse) -> {
            ps.setString(1, namespace);
            ps.setString(2, synapse.fromUnitId());
            ps.setString(3, synapse.toUnitId());
            ps.setString(4, synapse.relationKind());
            ps.setDouble(5, synapse.weight());
            ps.setTimestamp(6, Timestamp.from(synapse.lastStrengthenedAt()));
        });
    }

    private static List<Synapse> remapSynapses(List<Synapse> synapses, Map<String, String> idMap) {
        if (synapses == null || synapses.isEmpty() || idMap.isEmpty()) {
            return synapses == null ? List.of() : synapses;
        }
        List<Synapse> remapped = new ArrayList<>(synapses.size());
        for (Synapse s : synapses) {
            String from = idMap.getOrDefault(s.fromUnitId(), s.fromUnitId());
            String to = idMap.getOrDefault(s.toUnitId(), s.toUnitId());
            if (!from.equals(to)) {
                remapped.add(new Synapse(from, to, s.relationKind(), s.weight(), s.coActivationCount(), s.lastStrengthenedAt()));
            }
        }
        return remapped;
    }

    private static List<EngramPosting> remapPostings(List<EngramPosting> postings, Map<String, String> idMap) {
        if (postings == null || postings.isEmpty() || idMap.isEmpty()) {
            return postings == null ? List.of() : postings;
        }
        List<EngramPosting> remapped = new ArrayList<>(postings.size());
        for (EngramPosting p : postings) {
            remapped.add(new EngramPosting(
                    idMap.getOrDefault(p.unitId(), p.unitId()),
                    p.eventId(),
                    p.strength(),
                    p.engramNorm()
            ));
        }
        return remapped;
    }

    private void upsertUnits(Connection connection, List<MemoryUnit> units) throws SQLException {
        String sql = "INSERT INTO assoc_units "
                + "(id, namespace, unit_type, label, normalized_label, doc_freq, activation_count, stability, created_at, last_activated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, normalized_label) DO UPDATE SET "
                + "  unit_type = EXCLUDED.unit_type, "
                + "  doc_freq = EXCLUDED.doc_freq, "
                + "  activation_count = GREATEST(assoc_units.activation_count, EXCLUDED.activation_count), "
                + "  stability = EXCLUDED.stability, "
                + "  last_activated_at = EXCLUDED.last_activated_at";
        PostgresJdbc.executeBatch(connection, sql, units, (conn, ps, unit) -> {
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
        });
    }

    private void upsertSynapses(Connection connection, List<Synapse> synapses) throws SQLException {
        String sql = "INSERT INTO assoc_synapses "
                + "(namespace, from_unit_id, to_unit_id, relation_kind, co_count, weight, last_strengthened_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, from_unit_id, to_unit_id, relation_kind) DO UPDATE SET "
                + "  co_count = EXCLUDED.co_count, "
                + "  weight = EXCLUDED.weight, "
                + "  last_strengthened_at = EXCLUDED.last_strengthened_at";
        PostgresJdbc.executeBatch(connection, sql, synapses, (conn, ps, synapse) -> {
            ps.setString(1, namespace);
            ps.setString(2, synapse.fromUnitId());
            ps.setString(3, synapse.toUnitId());
            ps.setString(4, synapse.relationKind());
            ps.setLong(5, synapse.coActivationCount());
            ps.setDouble(6, synapse.weight());
            ps.setTimestamp(7, Timestamp.from(synapse.lastStrengthenedAt()));
        });
    }

    private void upsertPostings(Connection connection, List<EngramPosting> postings) throws SQLException {
        String sql = "INSERT INTO assoc_engram_postings "
                + "(namespace, unit_id, event_id, strength, engram_norm) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (namespace, unit_id, event_id) DO UPDATE SET "
                + "  strength = EXCLUDED.strength, "
                + "  engram_norm = EXCLUDED.engram_norm";
        PostgresJdbc.executeBatch(connection, sql, postings, (conn, ps, posting) -> {
            ps.setString(1, namespace);
            ps.setString(2, posting.unitId());
            ps.setString(3, posting.eventId());
            ps.setDouble(4, posting.strength());
            ps.setDouble(5, posting.engramNorm());
        });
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
}
