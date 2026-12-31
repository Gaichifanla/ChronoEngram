package com.jinjin.memory.infrastructure.persistence.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

public final class PostgresDataSourceFactory {
    private static final Logger LOGGER = Logger.getLogger(PostgresDataSourceFactory.class.getName());
    private static final String SCHEMA_RESOURCE = "/db/V1__init_schema.sql";
    private static final List<String> SCHEMA_RESOURCES = List.of(
            "/db/V1__init_schema.sql",
            "/db/V2__associative_schema.sql",
            "/db/V3__derived_index_consistency.sql",
            "/db/V4__graph_semantic_uniqueness.sql",
            "/db/V5__expected_posting_count.sql"
    );

    private PostgresDataSourceFactory() {
    }

    public static HikariDataSource create(PostgresConfig config) throws IOException {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(config.jdbcUrl());
        hikari.setUsername(config.username());
        hikari.setPassword(config.password());
        hikari.setMaximumPoolSize(config.maxPoolSize());
        hikari.setPoolName("chrono-engram-pg-pool");
        hikari.setConnectionTimeout(10_000);
        HikariDataSource dataSource = new HikariDataSource(hikari);
        if (config.autoInitSchema()) {
            initializeSchema(dataSource);
        }
        return dataSource;
    }

    /**
     * Applies only unapplied schema migrations in order, protected by a PostgreSQL advisory lock
     * and recorded in {@code chrono_schema_migrations}, so subsequent startups do not re-run heavy
     * deduplication / backfill migrations.
     */
    public static void initializeSchema(DataSource dataSource) throws IOException {
        try (Connection connection = dataSource.getConnection()) {
            try (Statement lockStmt = connection.createStatement()) {
                lockStmt.execute("SELECT pg_advisory_lock(hashtext('chrono_schema_migrations'))");
            }
            try {
                try (Statement metaStmt = connection.createStatement()) {
                    metaStmt.execute("""
                            CREATE TABLE IF NOT EXISTS chrono_schema_migrations (
                                version    VARCHAR(64) PRIMARY KEY,
                                applied_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                            )
                            """);
                }
                Set<String> applied = loadAppliedVersions(connection);
                int executedMigrations = 0;
                int executedStatements = 0;
                for (String resource : SCHEMA_RESOURCES) {
                    String version = migrationVersion(resource);
                    if (applied.contains(version)) {
                        continue;
                    }
                    List<String> statements = splitSqlStatements(loadSchemaSql(resource));
                    boolean prevAutoCommit = connection.getAutoCommit();
                    connection.setAutoCommit(false);
                    try (Statement stmt = connection.createStatement()) {
                        for (String ddl : statements) {
                            stmt.execute(ddl);
                            executedStatements++;
                        }
                        try (PreparedStatement mark = connection.prepareStatement(
                                "INSERT INTO chrono_schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING")) {
                            mark.setString(1, version);
                            mark.executeUpdate();
                        }
                        connection.commit();
                        executedMigrations++;
                    } catch (SQLException e) {
                        try {
                            connection.rollback();
                        } catch (SQLException suppressed) {
                            e.addSuppressed(suppressed);
                        }
                        throw e;
                    } finally {
                        connection.setAutoCommit(prevAutoCommit);
                    }
                }
                if (executedMigrations > 0) {
                    LOGGER.info("PostgreSQL Schema 迁移完成（新应用 " + executedMigrations
                            + " 个版本，执行 " + executedStatements + " 条 DDL 语句）");
                }
            } finally {
                try (Statement unlockStmt = connection.createStatement()) {
                    unlockStmt.execute("SELECT pg_advisory_unlock(hashtext('chrono_schema_migrations'))");
                } catch (SQLException ignored) {
                    // Connection closing releases session advisory lock as well.
                }
            }
        } catch (SQLException e) {
            throw new IOException("初始化 PostgreSQL Schema 失败: " + e.getMessage(), e);
        }
    }

    private static Set<String> loadAppliedVersions(Connection connection) throws SQLException {
        Set<String> versions = new LinkedHashSet<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT version FROM chrono_schema_migrations")) {
            while (rs.next()) {
                versions.add(rs.getString("version"));
            }
        }
        return versions;
    }

    static String migrationVersion(String resourcePath) {
        int slash = resourcePath.lastIndexOf('/');
        return slash >= 0 ? resourcePath.substring(slash + 1) : resourcePath;
    }

    static String loadSchemaSql() throws IOException {
        return loadSchemaSql(SCHEMA_RESOURCE);
    }

    static String loadSchemaSql(String resource) throws IOException {
        try (InputStream stream = PostgresDataSourceFactory.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IOException("未找到 Schema 资源文件: " + resource);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static List<String> splitSqlStatements(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                String stmt = current.toString().trim();
                if (stmt.endsWith(";")) {
                    stmt = stmt.substring(0, stmt.length() - 1).trim();
                }
                if (!stmt.isEmpty()) {
                    statements.add(stmt);
                }
                current.setLength(0);
            }
        }
        String tail = current.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }
}
