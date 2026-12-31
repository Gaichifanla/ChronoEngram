package com.jinjin.memory.infrastructure.persistence.postgres;

import com.jinjin.memory.domain.MemoryScope;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PostgresInfrastructureTest {

    @Test
    void pgVectorCodecRoundTrip() {
        List<Double> original = List.of(0.125, -0.5, 0.0, 1.0);
        String encoded = PgVectorCodec.encode(original);
        assertEquals("[0.125,-0.5,0.0,1.0]", encoded);
        assertEquals(original, PgVectorCodec.decode(encoded));
    }

    @Test
    void pgVectorCodecHandlesEmptyAndNonFinite() {
        assertNull(PgVectorCodec.encode(List.of()));
        assertNull(PgVectorCodec.encode(null));
        assertTrue(PgVectorCodec.decode(null).isEmpty());
        assertTrue(PgVectorCodec.decode("[]").isEmpty());

        String encoded = PgVectorCodec.encode(List.of(Double.NaN, Double.POSITIVE_INFINITY, 0.5));
        assertEquals("[0.0,0.0,0.5]", encoded);
    }

    @Test
    void postgresConfigDetectsStorageMode() {
        assertFalse(PostgresConfig.isPostgresEnabled(Map.of()));
        assertFalse(PostgresConfig.isPostgresEnabled(Map.of("CHRONO_STORAGE", "jsonl")));
        assertTrue(PostgresConfig.isPostgresEnabled(Map.of("CHRONO_STORAGE", "postgres")));
        assertTrue(PostgresConfig.isPostgresEnabled(Map.of("CHRONO_STORAGE", "pg")));
        assertTrue(PostgresConfig.isPostgresEnabled(Map.of("CHRONO_PG_URL", "jdbc:postgresql://localhost:5432/test")));
        assertFalse(PostgresConfig.isPostgresEnabled(Map.of(
                "CHRONO_STORAGE", "jsonl",
                "CHRONO_PG_URL", "jdbc:postgresql://localhost:5432/test"
        )));
    }

    @Test
    void postgresConfigParsesScopeAndDefaults() {
        PostgresConfig config = PostgresConfig.fromMap(Map.of(
                "CHRONO_NAMESPACE", "work",
                "CHRONO_USER_ID", "alice",
                "CHRONO_AGENT_ID", "claude-code",
                "CHRONO_PG_POOL_SIZE", "16",
                "CHRONO_PG_AUTO_INIT", "false"
        ));
        assertEquals(PostgresConfig.DEFAULT_URL, config.jdbcUrl());
        assertEquals("work", config.namespace());
        assertEquals("alice", config.userId());
        assertEquals("claude-code", config.agentId());
        assertEquals(16, config.maxPoolSize());
        assertFalse(config.autoInitSchema());
    }

    @Test
    void classpathPropertiesLoadAndEnvOverridesFile() {
        Map<String, String> fileProps = PostgresConfig.loadFileProperties();
        assertEquals("postgres", fileProps.get("chrono.storage"));
        assertTrue(PostgresConfig.isPostgresEnabled(fileProps, Map.of()));
        assertFalse(PostgresConfig.isPostgresEnabled(fileProps, Map.of("CHRONO_STORAGE", "jsonl")));

        PostgresConfig resolved = PostgresConfig.resolve(fileProps, Map.of("CHRONO_PG_USER", "custom_user"));
        assertEquals("custom_user", resolved.username());
        assertEquals("postgres", resolved.password());
    }

    @Test
    void schemaSqlLoadsAndSplitsCleanly() throws IOException {
        String sql = PostgresDataSourceFactory.loadSchemaSql();
        List<String> statements = PostgresDataSourceFactory.splitSqlStatements(sql);
        assertTrue(statements.size() >= 15, "Expected extensions, tables, and indexes in V1__init_schema.sql");
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE EXTENSION IF NOT EXISTS vector")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE EXTENSION IF NOT EXISTS pg_trgm")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS memory_events")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS memory_event_relations")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS memory_graph_nodes")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS memory_graph_links")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("USING hnsw")));
    }

    @Test
    void consistencyV3MigrationSqlLoadsAndDeduplicatesBeforeUniqueIndexes() throws IOException {
        String v3Sql = PostgresDataSourceFactory.loadSchemaSql("/db/V3__derived_index_consistency.sql");
        List<String> statements = PostgresDataSourceFactory.splitSqlStatements(v3Sql);
        assertTrue(statements.size() >= 6, "Expected dedup deletes, unique indexes, claim table, and backfill in V3");
        int dedupRelIdx = indexOfContaining(statements, "DELETE FROM memory_event_relations");
        int uqRelIdx = indexOfContaining(statements, "uq_memory_event_relations_edge");
        int dedupLinkIdx = indexOfContaining(statements, "DELETE FROM memory_graph_links");
        int uqLinkIdx = indexOfContaining(statements, "uq_memory_graph_links_edge");
        assertTrue(dedupRelIdx >= 0 && uqRelIdx > dedupRelIdx, "Must deduplicate timeline relations before unique index");
        assertTrue(dedupLinkIdx >= 0 && uqLinkIdx > dedupLinkIdx, "Must deduplicate graph links before unique index");
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS assoc_indexed_events")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("INSERT INTO assoc_indexed_events")));

        String v4Sql = PostgresDataSourceFactory.loadSchemaSql("/db/V4__graph_semantic_uniqueness.sql");
        List<String> v4Statements = PostgresDataSourceFactory.splitSqlStatements(v4Sql);
        int deleteDupsIdx = indexOfContaining(v4Statements, "DELETE FROM memory_graph_nodes");
        int uqNodeIdx = indexOfContaining(v4Statements, "uq_memory_graph_semantic_node");
        assertTrue(deleteDupsIdx >= 0 && uqNodeIdx > deleteDupsIdx,
                "V4 must merge duplicate semantic nodes before creating partial unique index");

        String v5Sql = PostgresDataSourceFactory.loadSchemaSql("/db/V5__expected_posting_count.sql");
        List<String> v5Statements = PostgresDataSourceFactory.splitSqlStatements(v5Sql);
        assertTrue(v5Statements.stream().anyMatch(s -> s.contains("expected_posting_count")),
                "V5 must add expected_posting_count column to assoc_indexed_events");

        assertEquals("work", new MemoryScope("work", "default", "default").derivedNamespace());
        assertEquals("work::u:alice::a:agent1",
                new MemoryScope("work", "alice", "agent1").derivedNamespace());
    }

    private static int indexOfContaining(List<String> statements, String needle) {
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    void associativeV2SchemaAndDefaultsLoadCleanly() throws IOException {
        String v2Sql = PostgresDataSourceFactory.loadSchemaSql("/db/V2__associative_schema.sql");
        List<String> statements = PostgresDataSourceFactory.splitSqlStatements(v2Sql);
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS assoc_units")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS assoc_synapses")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS assoc_engram_postings")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("CREATE TABLE IF NOT EXISTS assoc_compaction_state")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("idx_assoc_synapses_spread")));
        assertTrue(statements.stream().anyMatch(s -> s.contains("idx_assoc_postings_lookup")));

        assertTrue(PostgresConfig.isAssociativeEnabled(Map.of(), Map.of(), true));
        assertTrue(PostgresConfig.isAssociativeEnabled(Map.of(), Map.of(), false));
        assertFalse(PostgresConfig.isAssociativeEnabled(Map.of(), Map.of("CHRONO_ASSOCIATIVE_ENABLED", "false"), true));
        assertFalse(PostgresConfig.isVectorEnabled(Map.of(), Map.of()));
        assertTrue(PostgresConfig.isVectorEnabled(Map.of(), Map.of("CHRONO_VECTOR_ENABLED", "true")));
        assertFalse(PostgresConfig.isConsolidationEmbedded(Map.of(), Map.of()));
        assertEquals(30L, PostgresConfig.consolidationIntervalSeconds(Map.of(), Map.of()));
        assertEquals(20, PostgresConfig.consolidationMajorEvery(Map.of(), Map.of()));
    }

    @Test
    void recursiveSpreadSqlStructureAndParameterCountsAreValid() {
        String unfiltered = PostgresAssociativeMemoryRepository.buildRecursiveSpreadSql(false);
        String filtered = PostgresAssociativeMemoryRepository.buildRecursiveSpreadSql(true);

        assertEquals(17, countPlaceholders(unfiltered), "Unfiltered recursive CTE SQL must bind exactly 17 parameters");
        assertEquals(18, countPlaceholders(filtered), "Relation-filtered recursive CTE SQL must bind exactly 18 parameters");

        assertTrue(unfiltered.startsWith("WITH RECURSIVE "));
        assertTrue(unfiltered.contains("params AS MATERIALIZED"));
        assertTrue(unfiltered.contains("CROSS JOIN LATERAL"));
        assertTrue(unfiltered.contains("e.to_unit_id <> sp.prev_unit_id"));
        assertTrue(unfiltered.contains("src_u.unit_type <> 'SCHEMA'"));
        assertTrue(unfiltered.contains("sp.hop < p.max_hops"));
        assertTrue(unfiltered.contains("FROM assoc_engram_postings p2"));
        assertTrue(unfiltered.contains("ORDER BY p2.strength DESC, p2.created_at DESC"));
        assertTrue(unfiltered.contains("NOT ev.deleted"));
        assertTrue(unfiltered.contains("ev.user_id = p.user_id AND ev.agent_id = p.agent_id"));
        assertFalse(unfiltered.contains("s.relation_kind = ANY(?)"));
        assertTrue(filtered.contains("s.relation_kind = ANY(?)"));
    }

    @Test
    void setBasedRecalibrateSqlAndCopyHelpersAreValid() {
        String noHubs = PostgresAssociativeMemoryRepository.buildRecalibrateWeightsSql(false);
        String withHubs = PostgresAssociativeMemoryRepository.buildRecalibrateWeightsSql(true);

        assertEquals(4, countPlaceholders(noHubs));
        assertEquals(6, countPlaceholders(withHubs));
        assertTrue(noHubs.contains("UPDATE assoc_synapses s"));
        assertTrue(withHubs.contains("s.from_unit_id = ANY(?)"));

        String hubSql = PostgresAssociativeMemoryRepository.buildFindHubUnitIdsSql();
        assertEquals(3, countPlaceholders(hubSql));
        assertTrue(hubSql.contains("unit_type = 'SCHEMA'"));
        assertTrue(hubSql.contains("doc_freq >= 20"));

        assertEquals("a\\tb\\nc\\\\d", PostgresAssociativeBulkLoader.escapeCopy("a\tb\nc\\d"));
        assertEquals("{\"Redis\",\"a\\\"b\"}", PostgresAssociativeBulkLoader.toPgTextArray(List.of("Redis", "a\"b")));
        assertEquals("{}", PostgresAssociativeBulkLoader.toPgTextArray(List.of()));
    }

    private static long countPlaceholders(String sql) {
        return sql.chars().filter(ch -> ch == '?').count();
    }
}
