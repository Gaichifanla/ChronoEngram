package com.jinjin.memory.infrastructure.persistence.postgres;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Shared PostgreSQL JDBC helper unifying transaction boundaries, chunked batching,
 * SQL array conversion, and SQLException-to-IOException translation across all PG repositories.
 */
public final class PostgresJdbc {
    public static final int DEFAULT_BATCH_SIZE = 500;

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException, IOException;
    }

    @FunctionalInterface
    public interface SqlConsumer {
        void accept(Connection connection) throws SQLException, IOException;
    }

    @FunctionalInterface
    public interface SqlBatchBinder<T> {
        void bind(Connection connection, PreparedStatement ps, T item) throws SQLException;
    }

    private PostgresJdbc() {
    }

    public static <T> T inTransaction(DataSource dataSource, String errorMessage, SqlFunction<T> work) throws IOException {
        try (Connection connection = dataSource.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = work.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException | IOException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException suppressed) {
                    e.addSuppressed(suppressed);
                }
                throw e;
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IOException(errorMessage + ": " + e.getMessage(), e);
        }
    }

    public static void inTransactionVoid(DataSource dataSource, String errorMessage, SqlConsumer work) throws IOException {
        inTransaction(dataSource, errorMessage, connection -> {
            work.accept(connection);
            return null;
        });
    }

    public static <T> int executeBatch(
            Connection connection,
            String sql,
            Collection<T> items,
            SqlBatchBinder<T> binder
    ) throws SQLException {
        return executeBatch(connection, sql, items, DEFAULT_BATCH_SIZE, binder);
    }

    public static <T> int executeBatch(
            Connection connection,
            String sql,
            Collection<T> items,
            int batchSize,
            SqlBatchBinder<T> binder
    ) throws SQLException {
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int effectiveBatchSize = Math.max(1, batchSize);
        int count = 0;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (T item : items) {
                binder.bind(connection, ps, item);
                ps.addBatch();
                if (++count % effectiveBatchSize == 0) {
                    ps.executeBatch();
                }
            }
            if (count % effectiveBatchSize != 0) {
                ps.executeBatch();
            }
        }
        return count;
    }

    public static Array toTextArray(Connection connection, Collection<String> values) throws SQLException {
        String[] array = (values == null || values.isEmpty()) ? new String[0] : values.toArray(String[]::new);
        return connection.createArrayOf("text", array);
    }

    public static Array toVarcharArray(Connection connection, Collection<String> values) throws SQLException {
        String[] array = (values == null || values.isEmpty()) ? new String[0] : values.toArray(String[]::new);
        return connection.createArrayOf("varchar", array);
    }

    public static List<String> fromStringArray(Array sqlArray) throws SQLException {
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

    public static String safe(String value) {
        return value == null ? "" : value;
    }
}
