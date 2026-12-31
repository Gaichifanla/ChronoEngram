package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryLinkType;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.domain.MemoryScope;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class PostgresMemoryGraphRepository implements MemoryGraphRepository {
    private static final String UPSERT_NODE_SQL = """
            INSERT INTO memory_graph_nodes (
                id, namespace, layer, label, summary, content,
                keywords, entities, confidence, importance,
                created_at, updated_at, last_activated_at, activation_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                layer = EXCLUDED.layer,
                label = EXCLUDED.label,
                summary = EXCLUDED.summary,
                content = EXCLUDED.content,
                keywords = EXCLUDED.keywords,
                entities = EXCLUDED.entities,
                confidence = EXCLUDED.confidence,
                importance = EXCLUDED.importance,
                updated_at = EXCLUDED.updated_at,
                last_activated_at = EXCLUDED.last_activated_at,
                activation_count = EXCLUDED.activation_count
            """;

    private static final String UPSERT_SEMANTIC_NODE_SQL = """
            INSERT INTO memory_graph_nodes (
                id, namespace, layer, label, summary, content,
                keywords, entities, confidence, importance,
                created_at, updated_at, last_activated_at, activation_count
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (namespace, layer, label) WHERE layer <> 'TRACE' DO UPDATE SET
                updated_at = GREATEST(memory_graph_nodes.updated_at, EXCLUDED.updated_at),
                last_activated_at = GREATEST(memory_graph_nodes.last_activated_at, EXCLUDED.last_activated_at)
            RETURNING id
            """;

    private static final String UPSERT_LINK_SQL = """
            INSERT INTO memory_graph_links (
                id, namespace, from_node_id, to_node_id, link_type,
                weight, confidence, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (namespace, from_node_id, to_node_id, link_type) DO UPDATE SET
                weight = GREATEST(memory_graph_links.weight, EXCLUDED.weight),
                confidence = GREATEST(memory_graph_links.confidence, EXCLUDED.confidence),
                updated_at = EXCLUDED.updated_at
            """;

    private final DataSource dataSource;
    private final String namespace;
    private final String eventNamespace;
    private final String userId;
    private final String agentId;

    public PostgresMemoryGraphRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.scope());
    }

    public PostgresMemoryGraphRepository(DataSource dataSource, String namespace) {
        this(dataSource, MemoryScope.ofNamespace(namespace));
    }

    public PostgresMemoryGraphRepository(DataSource dataSource, MemoryScope scope) {
        this.dataSource = dataSource;
        this.namespace = scope.derivedNamespace();
        this.eventNamespace = scope.namespace();
        this.userId = scope.userId();
        this.agentId = scope.agentId();
    }

    @Override
    public Optional<MemoryNode> findNodeByLayerAndLabel(String layer, String label) throws IOException {
        String sql = "SELECT id, layer, label, summary, content, keywords, entities, confidence, importance,"
                + " created_at, updated_at, last_activated_at, activation_count"
                + " FROM memory_graph_nodes WHERE namespace = ? AND layer = ? AND label = ? LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, layer);
            ps.setString(3, label);
            List<MemoryNode> nodes = readNodes(ps);
            return nodes.isEmpty() ? Optional.empty() : Optional.of(nodes.getFirst());
        } catch (SQLException e) {
            throw new IOException("查询 PostgreSQL memory_graph_nodes 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void appendNode(MemoryNode node) throws IOException {
        appendNodes(List.of(node));
    }

    @Override
    public void appendNodes(List<MemoryNode> nodes) throws IOException {
        if (nodes == null || nodes.isEmpty()) {
            return;
        }
        PostgresJdbc.inTransactionVoid(dataSource, "写入 PostgreSQL memory_graph_nodes 失败",
                connection -> PostgresJdbc.executeBatch(connection, UPSERT_NODE_SQL, nodes, this::bindNode));
    }

    @Override
    public void appendLink(MemoryLink link) throws IOException {
        appendLinks(List.of(link));
    }

    @Override
    public void appendLinks(List<MemoryLink> links) throws IOException {
        if (links == null || links.isEmpty()) {
            return;
        }
        PostgresJdbc.inTransactionVoid(dataSource, "写入 PostgreSQL memory_graph_links 失败",
                connection -> PostgresJdbc.executeBatch(connection, UPSERT_LINK_SQL, links,
                        (conn, ps, link) -> bindLink(ps, link)));
    }

    @Override
    public List<MemoryNode> loadNodes() throws IOException {
        String sql = "SELECT id, layer, label, summary, content, keywords, entities, confidence, importance,"
                + " created_at, updated_at, last_activated_at, activation_count"
                + " FROM memory_graph_nodes WHERE namespace = ? ORDER BY created_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            return readNodes(ps);
        } catch (SQLException e) {
            throw new IOException("加载 PostgreSQL memory_graph_nodes 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryLink> loadLinks() throws IOException {
        String sql = "SELECT id, from_node_id, to_node_id, link_type, weight, confidence, created_at, updated_at"
                + " FROM memory_graph_links WHERE namespace = ? ORDER BY created_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            List<MemoryLink> links = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    links.add(new MemoryLink(
                            rs.getString("id"),
                            rs.getString("from_node_id"),
                            rs.getString("to_node_id"),
                            MemoryLinkType.valueOf(rs.getString("link_type")),
                            rs.getDouble("weight"),
                            rs.getDouble("confidence"),
                            rs.getTimestamp("created_at").toInstant(),
                            rs.getTimestamp("updated_at").toInstant()
                    ));
                }
            }
            return links;
        } catch (SQLException e) {
            throw new IOException("加载 PostgreSQL memory_graph_links 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void clear() throws IOException {
        PostgresJdbc.inTransactionVoid(dataSource, "清空 PostgreSQL 图表失败", connection -> {
            try (PreparedStatement delLinks = connection.prepareStatement(
                    "DELETE FROM memory_graph_links WHERE namespace = ?")) {
                delLinks.setString(1, namespace);
                delLinks.executeUpdate();
            }
            try (PreparedStatement delNodes = connection.prepareStatement(
                    "DELETE FROM memory_graph_nodes WHERE namespace = ?")) {
                delNodes.setString(1, namespace);
                delNodes.executeUpdate();
            }
        });
    }

    @Override
    public void appendNodesAndLinks(List<MemoryNode> nodes, List<MemoryLink> links) throws IOException {
        boolean hasNodes = nodes != null && !nodes.isEmpty();
        boolean hasLinks = links != null && !links.isEmpty();
        if (!hasNodes && !hasLinks) {
            return;
        }
        PostgresJdbc.inTransactionVoid(dataSource, "原子写入 PostgreSQL 分层图节点与边失败", connection -> {
            // Collect all referenced TRACE event IDs (from TRACE nodes or DERIVED_FROM links)
            Set<String> traceEventIds = new LinkedHashSet<>();
            if (hasNodes) {
                for (MemoryNode node : nodes) {
                    if (node.layer() == MemoryLayer.TRACE) {
                        traceEventIds.add(node.id());
                    }
                }
            }
            if (hasLinks) {
                for (MemoryLink link : links) {
                    if (link.type() == MemoryLinkType.DERIVED_FROM) {
                        traceEventIds.add(link.fromNodeId());
                    }
                }
            }

            // Lock referenced primary events FOR SHARE so concurrent soft-delete cannot race with graph indexing
            Set<String> activeEventIds = traceEventIds.isEmpty()
                    ? Set.of()
                    : lockActiveEventIdsForShare(connection, traceEventIds);

            List<MemoryNode> semanticNodes = new ArrayList<>();
            List<MemoryNode> traceNodes = new ArrayList<>();
            if (hasNodes) {
                for (MemoryNode n : nodes) {
                    if (n.layer() == MemoryLayer.TRACE) {
                        if (activeEventIds.contains(n.id())) {
                            traceNodes.add(n);
                        }
                    } else {
                        semanticNodes.add(n);
                    }
                }
            }

            // Upsert non-TRACE semantic nodes in deterministic (layer, label) order and capture canonical DB IDs
            Map<String, String> canonicalNodeIds = upsertSemanticNodesAndResolveIds(connection, semanticNodes);
            if (!traceNodes.isEmpty()) {
                PostgresJdbc.executeBatch(connection, UPSERT_NODE_SQL, traceNodes, this::bindNode);
            }

            List<MemoryLink> remappedLinks = new ArrayList<>();
            if (hasLinks) {
                for (MemoryLink l : links) {
                    if (l.type() == MemoryLinkType.DERIVED_FROM && !activeEventIds.contains(l.fromNodeId())) {
                        continue;
                    }
                    String fromId = canonicalNodeIds.getOrDefault(l.fromNodeId(), l.fromNodeId());
                    String toId = canonicalNodeIds.getOrDefault(l.toNodeId(), l.toNodeId());
                    if (!fromId.equals(toId)) {
                        remappedLinks.add(new MemoryLink(
                                l.id(), fromId, toId, l.type(), l.weight(), l.confidence(), l.createdAt(), l.updatedAt()
                        ));
                    }
                }
            }
            if (!remappedLinks.isEmpty()) {
                PostgresJdbc.executeBatch(connection, UPSERT_LINK_SQL, remappedLinks,
                        (conn, ps, link) -> bindLink(ps, link));
            }
        });
    }

    private Map<String, String> upsertSemanticNodesAndResolveIds(
            Connection connection,
            List<MemoryNode> semanticNodes
    ) throws SQLException {
        if (semanticNodes == null || semanticNodes.isEmpty()) {
            return Map.of();
        }
        List<MemoryNode> sorted = semanticNodes.stream()
                .sorted(Comparator.comparing((MemoryNode n) -> n.layer().name())
                        .thenComparing(MemoryNode::label))
                .toList();
        Map<String, String> idMap = new LinkedHashMap<>();
        try (PreparedStatement ps = connection.prepareStatement(UPSERT_SEMANTIC_NODE_SQL)) {
            for (MemoryNode node : sorted) {
                bindNode(connection, ps, node);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        idMap.put(node.id(), rs.getString("id"));
                    }
                }
            }
        }
        return idMap;
    }

    private Set<String> lockActiveEventIdsForShare(Connection connection, Set<String> eventIds) throws SQLException {
        List<String> sorted = eventIds.stream().sorted().toList();
        String sql = "SELECT id, deleted FROM memory_events "
                + "WHERE namespace = ? AND user_id = ? AND agent_id = ? AND id = ANY(?) "
                + "ORDER BY id ASC FOR SHARE";
        Set<String> active = new LinkedHashSet<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setArray(4, PostgresJdbc.toVarcharArray(connection, sorted));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!rs.getBoolean("deleted")) {
                        active.add(rs.getString("id"));
                    }
                }
            }
        }
        return active;
    }

    @Override
    public Set<String> findExistingTraceIds(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Set.of();
        }
        String sql = "SELECT id FROM memory_graph_nodes WHERE namespace = ? AND layer = 'TRACE' AND id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, PostgresJdbc.toVarcharArray(connection, eventIds));
            Set<String> found = new LinkedHashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString("id"));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new IOException("查询 PostgreSQL TRACE 节点失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Set<String> findCompleteTraceIds(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Set.of();
        }
        String sql = "SELECT n.id FROM memory_graph_nodes n "
                + "WHERE n.namespace = ? AND n.layer = 'TRACE' AND n.id = ANY(?) "
                + "AND EXISTS ("
                + "  SELECT 1 FROM memory_graph_links l "
                + "  WHERE l.namespace = n.namespace AND l.from_node_id = n.id"
                + ")";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, PostgresJdbc.toVarcharArray(connection, eventIds));
            Set<String> found = new LinkedHashSet<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString("id"));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new IOException("查询 PostgreSQL 完整 TRACE 节点失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, Integer> countOutgoingDerivedLinks(Collection<String> eventIds) throws IOException {
        if (eventIds == null || eventIds.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT from_node_id, COUNT(*) AS cnt "
                + "FROM memory_graph_links "
                + "WHERE namespace = ? AND from_node_id = ANY(?) AND link_type = 'DERIVED_FROM' "
                + "GROUP BY from_node_id";
        Map<String, Integer> counts = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setArray(2, PostgresJdbc.toVarcharArray(connection, eventIds));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    counts.put(rs.getString("from_node_id"), rs.getInt("cnt"));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new IOException("统计 PostgreSQL TRACE 出边数量失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<String> findSuspectIncompleteGraphEventIds(int limit) throws IOException {
        int safeLimit = Math.max(1, limit);
        String sql = "SELECT e.id "
                + "FROM memory_events e "
                + "WHERE e.namespace = ? AND e.user_id = ? AND e.agent_id = ? AND NOT e.deleted "
                + "  AND ("
                + "    NOT EXISTS ("
                + "      SELECT 1 FROM memory_graph_nodes n "
                + "      WHERE n.namespace = ? AND n.layer = 'TRACE' AND n.id = e.id"
                + "    ) "
                + "    OR ("
                + "      SELECT COUNT(*) FROM memory_graph_links l "
                + "      WHERE l.namespace = ? AND l.from_node_id = e.id AND l.link_type = 'DERIVED_FROM'"
                + "    ) < GREATEST(1, "
                + "      (SELECT COUNT(DISTINCT btrim(x)) FROM unnest(e.entities) AS x WHERE btrim(x) <> '') "
                + "      + CASE WHEN e.concept_label <> '' AND NOT (e.concept_label = ANY(e.entities)) THEN 1 ELSE 0 END"
                + "    )"
                + "  ) "
                + "LIMIT ?";
        List<String> suspects = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, namespace);
            ps.setString(5, namespace);
            ps.setInt(6, safeLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    suspects.add(rs.getString("id"));
                }
            }
            return suspects;
        } catch (SQLException e) {
            throw new IOException("查询缺失或部分损坏分层图的事件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, MemoryNode> findNodesByLayerAndLabels(Map<MemoryLayer, Set<String>> labelsByLayer) throws IOException {
        if (labelsByLayer == null || labelsByLayer.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT id, layer, label, summary, content, keywords, entities, confidence, importance,"
                + " created_at, updated_at, last_activated_at, activation_count"
                + " FROM memory_graph_nodes WHERE namespace = ? AND layer = ? AND label = ANY(?)";
        Map<String, MemoryNode> result = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            for (Map.Entry<MemoryLayer, Set<String>> entry : labelsByLayer.entrySet()) {
                if (entry.getValue() == null || entry.getValue().isEmpty()) {
                    continue;
                }
                ps.setString(1, namespace);
                ps.setString(2, entry.getKey().name());
                ps.setArray(3, PostgresJdbc.toTextArray(connection, entry.getValue()));
                for (MemoryNode node : readNodes(ps)) {
                    result.putIfAbsent(node.layer().name() + ":" + node.label(), node);
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IOException("按层级和标签批量查询 PostgreSQL memory_graph_nodes 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void deleteTraceNode(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        PostgresJdbc.inTransactionVoid(dataSource, "删除 PostgreSQL TRACE 节点失败", connection -> {
            try (PreparedStatement delLinks = connection.prepareStatement(
                    "DELETE FROM memory_graph_links WHERE namespace = ? AND (from_node_id = ? OR to_node_id = ?)")) {
                delLinks.setString(1, namespace);
                delLinks.setString(2, eventId);
                delLinks.setString(3, eventId);
                delLinks.executeUpdate();
            }
            try (PreparedStatement delNode = connection.prepareStatement(
                    "DELETE FROM memory_graph_nodes WHERE namespace = ? AND layer = 'TRACE' AND id = ?")) {
                delNode.setString(1, namespace);
                delNode.setString(2, eventId);
                delNode.executeUpdate();
            }
        });
    }

    private void bindNode(Connection connection, PreparedStatement ps, MemoryNode node) throws SQLException {
        ps.setString(1, node.id());
        ps.setString(2, namespace);
        ps.setString(3, node.layer().name());
        ps.setString(4, PostgresJdbc.safe(node.label()));
        ps.setString(5, PostgresJdbc.safe(node.summary()));
        ps.setString(6, PostgresJdbc.safe(node.content()));
        ps.setArray(7, PostgresJdbc.toTextArray(connection, node.keywords()));
        ps.setArray(8, PostgresJdbc.toTextArray(connection, node.entities()));
        ps.setDouble(9, node.confidence());
        ps.setInt(10, node.importance());
        ps.setTimestamp(11, Timestamp.from(node.createdAt()));
        ps.setTimestamp(12, Timestamp.from(node.updatedAt()));
        ps.setTimestamp(13, Timestamp.from(node.lastActivatedAt()));
        ps.setLong(14, node.activationCount());
    }

    private void bindLink(PreparedStatement ps, MemoryLink link) throws SQLException {
        ps.setString(1, link.id());
        ps.setString(2, namespace);
        ps.setString(3, link.fromNodeId());
        ps.setString(4, link.toNodeId());
        ps.setString(5, link.type().name());
        ps.setDouble(6, link.weight());
        ps.setDouble(7, link.confidence());
        ps.setTimestamp(8, Timestamp.from(link.createdAt()));
        ps.setTimestamp(9, Timestamp.from(link.updatedAt()));
    }

    private List<MemoryNode> readNodes(PreparedStatement ps) throws SQLException {
        List<MemoryNode> nodes = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                nodes.add(new MemoryNode(
                        rs.getString("id"),
                        MemoryLayer.valueOf(rs.getString("layer")),
                        PostgresJdbc.safe(rs.getString("label")),
                        PostgresJdbc.safe(rs.getString("summary")),
                        PostgresJdbc.safe(rs.getString("content")),
                        PostgresJdbc.fromStringArray(rs.getArray("keywords")),
                        PostgresJdbc.fromStringArray(rs.getArray("entities")),
                        rs.getDouble("confidence"),
                        rs.getInt("importance"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getTimestamp("updated_at").toInstant(),
                        rs.getTimestamp("last_activated_at").toInstant(),
                        rs.getLong("activation_count")
                ));
            }
        }
        return nodes;
    }
}
