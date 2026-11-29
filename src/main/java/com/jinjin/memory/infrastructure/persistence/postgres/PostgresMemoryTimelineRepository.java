package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.EventRelationType;
import com.jinjin.memory.domain.MemoryEventRelation;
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
            ON CONFLICT (id) DO UPDATE SET
                topic_key = EXCLUDED.topic_key,
                from_event_id = EXCLUDED.from_event_id,
                to_event_id = EXCLUDED.to_event_id,
                relation_type = EXCLUDED.relation_type,
                confidence = EXCLUDED.confidence
            """;

    private final DataSource dataSource;
    private final String namespace;

    public PostgresMemoryTimelineRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.namespace());
    }

    public PostgresMemoryTimelineRepository(DataSource dataSource, String namespace) {
        this.dataSource = dataSource;
        this.namespace = namespace;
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
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(INSERT_SQL)) {
            bind(ps, relation);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("写入 PostgreSQL memory_event_relations 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void replaceAll(List<MemoryEventRelation> relations) throws IOException {
        String deleteSql = "DELETE FROM memory_event_relations WHERE namespace = ?";
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement del = connection.prepareStatement(deleteSql)) {
                    del.setString(1, namespace);
                    del.executeUpdate();
                }
                if (relations != null && !relations.isEmpty()) {
                    try (PreparedStatement ps = connection.prepareStatement(INSERT_SQL)) {
                        int count = 0;
                        for (MemoryEventRelation relation : relations) {
                            bind(ps, relation);
                            ps.addBatch();
                            if (++count % 500 == 0) {
                                ps.executeBatch();
                            }
                        }
                        ps.executeBatch();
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
            throw new IOException("替换 PostgreSQL memory_event_relations 失败: " + e.getMessage(), e);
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
