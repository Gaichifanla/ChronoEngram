package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryLayer;
import com.jinjin.memory.domain.MemoryLink;
import com.jinjin.memory.domain.MemoryLinkType;
import com.jinjin.memory.domain.MemoryNode;
import com.jinjin.memory.infrastructure.persistence.MemoryGraphRepository;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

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

    private static final String UPSERT_LINK_SQL = """
            INSERT INTO memory_graph_links (
                id, namespace, from_node_id, to_node_id, link_type,
                weight, confidence, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO UPDATE SET
                from_node_id = EXCLUDED.from_node_id,
                to_node_id = EXCLUDED.to_node_id,
                link_type = EXCLUDED.link_type,
                weight = EXCLUDED.weight,
                confidence = EXCLUDED.confidence,
                updated_at = EXCLUDED.updated_at
            """;

    private final DataSource dataSource;
    private final String namespace;

    public PostgresMemoryGraphRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.namespace());
    }

    public PostgresMemoryGraphRepository(DataSource dataSource, String namespace) {
        this.dataSource = dataSource;
        this.namespace = namespace;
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
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement ps = connection.prepareStatement(UPSERT_NODE_SQL)) {
                int count = 0;
                for (MemoryNode node : nodes) {
                    bindNode(connection, ps, node);
                    ps.addBatch();
                    if (++count % 500 == 0) {
                        ps.executeBatch();
                    }
                }
                ps.executeBatch();
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("写入 PostgreSQL memory_graph_nodes 失败: " + e.getMessage(), e);
        }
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
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement ps = connection.prepareStatement(UPSERT_LINK_SQL)) {
                int count = 0;
                for (MemoryLink link : links) {
                    bindLink(ps, link);
                    ps.addBatch();
                    if (++count % 500 == 0) {
                        ps.executeBatch();
                    }
                }
                ps.executeBatch();
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("写入 PostgreSQL memory_graph_links 失败: " + e.getMessage(), e);
        }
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
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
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
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("清空 PostgreSQL 图表失败: " + e.getMessage(), e);
        }
    }

    private void bindNode(Connection connection, PreparedStatement ps, MemoryNode node) throws SQLException {
        ps.setString(1, node.id());
        ps.setString(2, namespace);
        ps.setString(3, node.layer().name());
        ps.setString(4, safe(node.label()));
        ps.setString(5, safe(node.summary()));
        ps.setString(6, safe(node.content()));
        ps.setArray(7, toTextArray(connection, node.keywords()));
        ps.setArray(8, toTextArray(connection, node.entities()));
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
                        safe(rs.getString("label")),
                        safe(rs.getString("summary")),
                        safe(rs.getString("content")),
                        fromTextArray(rs.getArray("keywords")),
                        fromTextArray(rs.getArray("entities")),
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

    private static Array toTextArray(Connection connection, List<String> values) throws SQLException {
        String[] array = (values == null || values.isEmpty()) ? new String[0] : values.toArray(String[]::new);
        return connection.createArrayOf("text", array);
    }

    private static List<String> fromTextArray(Array sqlArray) throws SQLException {
        if (sqlArray == null) {
            return List.of();
        }
        Object raw = sqlArray.getArray();
        if (raw instanceof String[] strings) {
            return List.of(strings);
        }
        if (raw instanceof Object[] objects) {
            List<String> list = new ArrayList<>(objects.length);
            for (Object item : objects) {
                if (item != null) {
                    list.add(item.toString());
                }
            }
            return List.copyOf(list);
        }
        return List.of();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
