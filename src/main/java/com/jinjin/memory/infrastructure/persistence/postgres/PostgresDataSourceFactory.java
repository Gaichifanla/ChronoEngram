package com.jinjin.memory.infrastructure.persistence.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

public final class PostgresDataSourceFactory {
    private static final Logger LOGGER = Logger.getLogger(PostgresDataSourceFactory.class.getName());
    private static final String SCHEMA_RESOURCE = "/db/V1__init_schema.sql";
    private static final List<String> SCHEMA_RESOURCES = List.of(
            "/db/V1__init_schema.sql",
            "/db/V2__associative_schema.sql",
            "/db/V3__derived_index_consistency.sql"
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

    public static void initializeSchema(DataSource dataSource) throws IOException {
        List<String> statements = new ArrayList<>();
        for (String resource : SCHEMA_RESOURCES) {
            statements.addAll(splitSqlStatements(loadSchemaSql(resource)));
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            for (String ddl : statements) {
                statement.execute(ddl);
            }
            LOGGER.info("PostgreSQL Schema 初始化完成（执行 " + statements.size() + " 条 DDL 语句）");
        } catch (SQLException e) {
            throw new IOException("初始化 PostgreSQL Schema 失败: " + e.getMessage(), e);
        }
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
