package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.EventType;
import com.jinjin.memory.domain.MemoryEvent;
import com.jinjin.memory.domain.TemporalPrecision;
import com.jinjin.memory.domain.TemporalRange;
import com.jinjin.memory.infrastructure.persistence.MemoryRepository;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public class PostgresMemoryRepository implements MemoryRepository {
    private static final String SELECT_COLUMNS = """
            id, topic_key, event_type, title, content, tags, entities,
            schema_label, theme_label, concept_label, embedding::text AS embedding_text,
            occurred_start, occurred_end, occurred_precision, occurred_expression,
            occurred_confidence, learned_at, source, confidence, deleted
            """;

    private static final String UPSERT_SQL = """
            INSERT INTO memory_events (
                id, namespace, user_id, agent_id, session_id,
                topic_key, event_type, title, content, tags, entities,
                schema_label, theme_label, concept_label, embedding,
                occurred_start, occurred_end, occurred_precision, occurred_expression,
                occurred_confidence, learned_at, source, confidence, deleted
            ) VALUES (
                ?, ?, ?, ?, '',
                ?, ?, ?, ?, ?, ?,
                ?, ?, ?, CAST(? AS vector),
                ?, ?, ?, ?,
                ?, ?, ?, ?, ?
            )
            ON CONFLICT (id) DO UPDATE SET
                topic_key = EXCLUDED.topic_key,
                event_type = EXCLUDED.event_type,
                title = EXCLUDED.title,
                content = EXCLUDED.content,
                tags = EXCLUDED.tags,
                entities = EXCLUDED.entities,
                schema_label = EXCLUDED.schema_label,
                theme_label = EXCLUDED.theme_label,
                concept_label = EXCLUDED.concept_label,
                embedding = COALESCE(EXCLUDED.embedding, memory_events.embedding),
                occurred_start = EXCLUDED.occurred_start,
                occurred_end = EXCLUDED.occurred_end,
                occurred_precision = EXCLUDED.occurred_precision,
                occurred_expression = EXCLUDED.occurred_expression,
                occurred_confidence = EXCLUDED.occurred_confidence,
                learned_at = EXCLUDED.learned_at,
                source = EXCLUDED.source,
                confidence = EXCLUDED.confidence,
                deleted = EXCLUDED.deleted
            """;

    private final DataSource dataSource;
    private final String namespace;
    private final String userId;
    private final String agentId;

    public PostgresMemoryRepository(DataSource dataSource, PostgresConfig config) {
        this(dataSource, config.namespace(), config.userId(), config.agentId());
    }

    public PostgresMemoryRepository(DataSource dataSource, String namespace, String userId, String agentId) {
        this.dataSource = dataSource;
        this.namespace = namespace;
        this.userId = userId;
        this.agentId = agentId;
    }

    @Override
    public void append(MemoryEvent record) throws IOException {
        appendAll(List.of(record));
    }

    @Override
    public void appendAll(List<MemoryEvent> records) throws IOException {
        if (records == null || records.isEmpty()) {
            return;
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement ps = connection.prepareStatement(UPSERT_SQL)) {
                int batchCount = 0;
                for (MemoryEvent record : records) {
                    bindUpsert(connection, ps, record);
                    ps.addBatch();
                    batchCount++;
                    if (batchCount % 500 == 0) {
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
            throw new IOException("写入 PostgreSQL memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryEvent> load() throws IOException {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ? ORDER BY learned_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("读取 PostgreSQL memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public void rewrite(List<MemoryEvent> records) throws IOException {
        String deleteSql = "DELETE FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?";
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement del = connection.prepareStatement(deleteSql)) {
                    del.setString(1, namespace);
                    del.setString(2, userId);
                    del.setString(3, agentId);
                    del.executeUpdate();
                }
                if (records != null && !records.isEmpty()) {
                    try (PreparedStatement ps = connection.prepareStatement(UPSERT_SQL)) {
                        int count = 0;
                        for (MemoryEvent record : records) {
                            bindUpsert(connection, ps, record);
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
            throw new IOException("重写 PostgreSQL memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Map<String, MemoryEvent> findByIds(java.util.Collection<String> ids) throws IOException {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted AND id = ANY(?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setArray(4, connection.createArrayOf("varchar", ids.toArray(String[]::new)));
            Map<String, MemoryEvent> map = new java.util.LinkedHashMap<>();
            for (MemoryEvent event : readEvents(ps)) {
                map.put(event.id(), event);
            }
            return map;
        } catch (SQLException e) {
            throw new IOException("按 ID 批量查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<MemoryEvent> findByIdPrefix(String idPrefix) throws IOException {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted AND id LIKE ? ORDER BY learned_at DESC LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, idPrefix + "%");
            List<MemoryEvent> results = readEvents(ps);
            return results.isEmpty() ? Optional.empty() : Optional.of(results.getFirst());
        } catch (SQLException e) {
            throw new IOException("按前缀查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<MemoryEvent> findLatestByTopic(String topicKey) throws IOException {
        if (topicKey == null || topicKey.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted AND topic_key = ? ORDER BY learned_at DESC LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, topicKey);
            List<MemoryEvent> results = readEvents(ps);
            return results.isEmpty() ? Optional.empty() : Optional.of(results.getFirst());
        } catch (SQLException e) {
            throw new IOException("按 topic_key 查询最新事件失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryEvent> findRecent(int limit) throws IOException {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted ORDER BY learned_at DESC LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setInt(4, Math.max(1, limit));
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("查询最近记忆失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryEvent> findLearnedAfter(Instant watermark, int limit) throws IOException {
        String sql = watermark == null
                ? "SELECT " + SELECT_COLUMNS
                        + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                        + " AND NOT deleted ORDER BY learned_at ASC LIMIT ?"
                : "SELECT " + SELECT_COLUMNS
                        + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                        + " AND NOT deleted AND learned_at > ? ORDER BY learned_at ASC LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            if (watermark == null) {
                ps.setInt(4, Math.max(1, limit));
            } else {
                ps.setTimestamp(4, Timestamp.from(watermark));
                ps.setInt(5, Math.max(1, limit));
            }
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("按水位线增量查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<MemoryEvent> findByTopicKeys(java.util.Collection<String> topicKeys) throws IOException {
        if (topicKeys == null || topicKeys.isEmpty()) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted AND topic_key = ANY(?) ORDER BY occurred_start ASC, learned_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setArray(4, connection.createArrayOf("text", topicKeys.toArray(String[]::new)));
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("按主题批量查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean softDelete(String id) throws IOException {
        String sql = "UPDATE memory_events SET deleted = TRUE WHERE id = ? AND namespace = ? AND user_id = ? AND agent_id = ? AND NOT deleted";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, namespace);
            ps.setString(3, userId);
            ps.setString(4, agentId);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IOException("软删除 memory_events 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int updateEmbeddings(Map<String, List<Double>> embeddingsById) throws IOException {
        if (embeddingsById == null || embeddingsById.isEmpty()) {
            return 0;
        }
        String sql = "UPDATE memory_events SET embedding = CAST(? AS vector) WHERE id = ? AND namespace = ? AND user_id = ? AND agent_id = ?";
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int updated = 0;
                for (Map.Entry<String, List<Double>> entry : embeddingsById.entrySet()) {
                    String literal = PgVectorCodec.encode(entry.getValue());
                    if (literal == null) {
                        continue;
                    }
                    ps.setString(1, literal);
                    ps.setString(2, entry.getKey());
                    ps.setString(3, namespace);
                    ps.setString(4, userId);
                    ps.setString(5, agentId);
                    ps.addBatch();
                    updated++;
                }
                ps.executeBatch();
                connection.commit();
                return updated;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException("批量更新 embedding 失败: " + e.getMessage(), e);
        }
    }

    /**
     * Trigram + ILIKE lexical candidate recall powered by pg_trgm GIN index.
     */
    public List<MemoryEvent> searchByTrigram(String query, int limit) throws IOException {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ? AND NOT deleted"
                + " AND (content ILIKE ? OR topic_key ILIKE ? OR similarity(content, ?) > 0.05 OR similarity(topic_key, ?) > 0.08)"
                + " ORDER BY GREATEST(similarity(content, ?), similarity(topic_key, ?)) DESC, learned_at DESC"
                + " LIMIT ?";
        String pattern = "%" + query.trim() + "%";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, pattern);
            ps.setString(5, pattern);
            ps.setString(6, query);
            ps.setString(7, query);
            ps.setString(8, query);
            ps.setString(9, query);
            ps.setInt(10, Math.max(1, limit));
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("pg_trgm 检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * Vector ANN cosine similarity recall powered by pgvector HNSW index.
     */
    public List<ScoredEvent> searchByVector(List<Double> queryEmbedding, int limit) throws IOException {
        String literal = PgVectorCodec.encode(queryEmbedding);
        if (literal == null) {
            return List.of();
        }
        String sql = "SELECT " + SELECT_COLUMNS
                + ", (1.0 - (embedding <=> CAST(? AS vector))) AS cosine_similarity"
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ?"
                + " AND NOT deleted AND embedding IS NOT NULL"
                + " ORDER BY embedding <=> CAST(? AS vector) ASC"
                + " LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, literal);
            ps.setString(2, namespace);
            ps.setString(3, userId);
            ps.setString(4, agentId);
            ps.setString(5, literal);
            ps.setInt(6, Math.max(1, limit));
            List<ScoredEvent> results = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(new ScoredEvent(mapRow(rs), rs.getDouble("cosine_similarity")));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IOException("pgvector 向量检索失败: " + e.getMessage(), e);
        }
    }

    /**
     * Bi-temporal range overlap query powered by PostgreSQL tstzrange GiST index.
     */
    public List<MemoryEvent> findByOccurredRange(Instant from, Instant to, int limit) throws IOException {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ? AND NOT deleted"
                + " AND occurred_range && tstzrange(?, ?, '[]')"
                + " ORDER BY occurred_start ASC, learned_at ASC LIMIT ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setTimestamp(4, Timestamp.from(from));
            ps.setTimestamp(5, Timestamp.from(to));
            ps.setInt(6, Math.max(1, limit));
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("时间区间查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    public List<MemoryEvent> findByTopicKey(String topicKey) throws IOException {
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM memory_events WHERE namespace = ? AND user_id = ? AND agent_id = ? AND NOT deleted"
                + " AND topic_key = ? ORDER BY occurred_start ASC, learned_at ASC";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, userId);
            ps.setString(3, agentId);
            ps.setString(4, topicKey);
            return readEvents(ps);
        } catch (SQLException e) {
            throw new IOException("按主题查询 memory_events 失败: " + e.getMessage(), e);
        }
    }

    public Map<String, Long> countActiveByNamespace() throws IOException {
        String sql = "SELECT namespace, COUNT(*) AS cnt FROM memory_events WHERE NOT deleted GROUP BY namespace ORDER BY namespace ASC";
        Map<String, Long> result = new java.util.LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.put(rs.getString("namespace"), rs.getLong("cnt"));
            }
            return result;
        } catch (SQLException e) {
            throw new IOException("统计 namespace 失败: " + e.getMessage(), e);
        }
    }

    public DataSource dataSource() {
        return dataSource;
    }

    private void bindUpsert(Connection connection, PreparedStatement ps, MemoryEvent record) throws SQLException {
        ps.setString(1, record.id());
        ps.setString(2, namespace);
        ps.setString(3, userId);
        ps.setString(4, agentId);
        ps.setString(5, safe(record.topicKey()));
        ps.setString(6, record.eventType().name());
        ps.setString(7, safe(record.title()));
        ps.setString(8, safe(record.content()));
        ps.setArray(9, toTextArray(connection, record.tags()));
        ps.setArray(10, toTextArray(connection, record.entities()));
        ps.setString(11, safe(record.schemaLabel()));
        ps.setString(12, safe(record.themeLabel()));
        ps.setString(13, safe(record.conceptLabel()));
        String vectorLiteral = PgVectorCodec.encode(record.embedding());
        if (vectorLiteral == null) {
            ps.setNull(14, Types.VARCHAR);
        } else {
            ps.setString(14, vectorLiteral);
        }
        ps.setTimestamp(15, Timestamp.from(record.occurredTime().start()));
        ps.setTimestamp(16, Timestamp.from(record.occurredTime().end()));
        ps.setString(17, record.occurredTime().precision().name());
        ps.setString(18, safe(record.occurredTime().originalExpression()));
        ps.setDouble(19, record.occurredTime().confidence());
        ps.setTimestamp(20, Timestamp.from(record.learnedAt()));
        ps.setString(21, safe(record.source()));
        ps.setDouble(22, record.confidence());
        ps.setBoolean(23, record.deleted());
    }

    private List<MemoryEvent> readEvents(PreparedStatement ps) throws SQLException {
        List<MemoryEvent> results = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                results.add(mapRow(rs));
            }
        }
        return results;
    }

    private MemoryEvent mapRow(ResultSet rs) throws SQLException {
        Instant occurredStart = rs.getTimestamp("occurred_start").toInstant();
        Instant occurredEnd = rs.getTimestamp("occurred_end").toInstant();
        TemporalPrecision precision = TemporalPrecision.valueOf(rs.getString("occurred_precision"));
        TemporalRange occurredTime = new TemporalRange(
                occurredStart,
                occurredEnd,
                precision,
                safe(rs.getString("occurred_expression")),
                rs.getDouble("occurred_confidence")
        );
        return new MemoryEvent(
                rs.getString("id"),
                safe(rs.getString("topic_key")),
                EventType.valueOf(rs.getString("event_type")),
                safe(rs.getString("title")),
                safe(rs.getString("content")),
                fromTextArray(rs.getArray("tags")),
                fromTextArray(rs.getArray("entities")),
                safe(rs.getString("schema_label")),
                safe(rs.getString("theme_label")),
                safe(rs.getString("concept_label")),
                PgVectorCodec.decode(rs.getString("embedding_text")),
                occurredTime,
                rs.getTimestamp("learned_at").toInstant(),
                safe(rs.getString("source")),
                rs.getDouble("confidence"),
                rs.getBoolean("deleted")
        );
    }

    private static Array toTextArray(Connection connection, List<String> values) throws SQLException {
        String[] array = (values == null || values.isEmpty())
                ? new String[0]
                : values.toArray(String[]::new);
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

    public record ScoredEvent(MemoryEvent event, double similarity) {
    }
}
