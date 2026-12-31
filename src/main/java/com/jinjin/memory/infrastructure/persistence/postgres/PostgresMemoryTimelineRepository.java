package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEventRelation;
import com.jinjin.memory.domain.MemoryScope;
import com.jinjin.memory.infrastructure.persistence.MemoryTimelineRepository;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class PostgresMemoryTimelineRepository implements MemoryTimelineRepository {
    private static final String INSERT_SQL = """
            INSERT INTO memory_event_relations (
                id, namespace, topic_key, from_event_id, to_event_id, relation_type, confidence
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (namespace, from_event_id, to_event_id, relation_type) DO UPDATE SET
                topic_key = EXCLUDED.topic_key,
                confidence = GREATEST(memory_event_relations.confidence, EXCLUDED.confidence)
            """;

    private final DataSource dataSource;
    private final String namespace;
    private final String eventNamespace;
    private final String userId;
    private final String agentId;

    public PostgresMemoryTimelineRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.scope());
    }

    public PostgresMemoryTimelineRepository(DataSource dataSource, String namespace) {
        this(dataSource, MemoryScope.ofNamespace(namespace));
    }

    public PostgresMemoryTimelineRepository(DataSource dataSource, MemoryScope scope) {
        this.dataSource = dataSource;
        this.namespace = scope.derivedNamespace();
        this.eventNamespace = scope.namespace();
        this.userId = scope.userId();
        this.agentId = scope.agentId();
    }

    @Override
    public List<MemoryEventRelation> loadRelations() throws IOException {
        String sql = "SELECT id, topic_key, from_event_id, to_event_id, relation_type, confidence"
                + " FROM memory_event_relations WHERE namespace = ? ORDER BY created_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            return readRelations(ps);
        } catch (SQLException e) {
            throw new IOException("读取 PostgreSQL memory_event_relations 失败: " + e.getMessage(), e);
        }
    }

    public List<MemoryEventRelation> findByTopicKey(String topicKey) throws IOException {
        String sql = "SELECT id, topic_key, from_event_id, to_event_id, relation_type, confidence"
                + " FROM memory_event_relations WHERE namespace = ? AND topic_key = ? ORDER BY created_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, topicKey);
            return readRelations(ps);
        } catch (SQLException e) {
            throw new IOException("按主题查询时间轴关系失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void append(MemoryEventRelation relation) throws IOException {
        if (relation == null) {
            return;
        }
        PostgresJdbc.inTransactionVoid(dataSource, "写入 PostgreSQL memory_event_relations 失败", connection -> {
            if (!bothEventsActiveForShare(connection, relation.fromEventId(), relation.toEventId())) {
                return;
            }
            try (PreparedStatement ps = connection.prepareStatement(INSERT_SQL)) {
                bind(ps, relation);
                ps.executeUpdate();
            }
        });
    }

    private boolean bothEventsActiveForShare(Connection connection, String fromId, String toId) throws SQLException {
        if (fromId == null || toId == null || fromId.isBlank() || toId.isBlank() || fromId.equals(toId)) {
            return false;
        }
        String first = fromId.compareTo(toId) <= 0 ? fromId : toId;
        String second = fromId.compareTo(toId) <= 0 ? toId : fromId;
        String sql = "SELECT id, deleted FROM memory_events "
                + "WHERE namespace = ? AND user_id = ? AND agent_id = ? AND id IN (?, ?) "
                + "ORDER BY id ASC FOR SHARE";
        int activeCount = 0;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, eventNamespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, first);
            ps.setString(5, second);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getBoolean("deleted")) {
                        return false;
                    }
                    activeCount++;
                }
            }
        }
        return activeCount == 2;
    }

    @Override
    public void replaceAll(List<MemoryEventRelation> relations) throws IOException {
        String deleteSql = "DELETE FROM memory_event_relations WHERE namespace = ?";
        PostgresJdbc.inTransactionVoid(dataSource, "替换 PostgreSQL memory_event_relations 失败", connection -> {
            try (PreparedStatement del = connection.prepareStatement(deleteSql)) {
                del.setString(1, namespace);
                del.executeUpdate();
            }
            PostgresJdbc.executeBatch(connection, INSERT_SQL, relations, (conn, ps, relation) -> bind(ps, relation));
        });
    }

    @Override
    public void deleteRelationsForEvent(String eventId) throws IOException {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        String sql = "DELETE FROM memory_event_relations WHERE namespace = ? AND (from_event_id = ? OR to_event_id = ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, eventId);
            ps.setString(3, eventId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("删除 PostgreSQL memory_event_relations 失败: " + e.getMessage(), e);
        }
    }

    private void bind(PreparedStatement ps, MemoryEventRelation relation) throws SQLException {
        ps.setString(1, relation.id());
        ps.setString(2, namespace);
        ps.setString(3, relation.topicKey() == null ? "" : relation.topicKey());
        ps.setString(4, relation.fromEventId());
        ps.setString(5, relation.toEventId());
        ps.setString(6, relation.type().name());
        ps.setDouble(7, relation.confidence());
    }

    private List<MemoryEventRelation> readRelations(PreparedStatement ps) throws SQLException {
        List<MemoryEventRelation> relations = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                relations.add(new MemoryEventRelation(
                        rs.getString("id"),
                        rs.getString("topic_key"),
                        rs.getString("from_event_id"),
                        rs.getString("to_event_id"),
                        EventRelationType.valueOf(rs.getString("relation_type")),
                        rs.getDouble("confidence")
                ));
            }
        }
        return relations;
    }
}
