package com.quote.workflow.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;

public class SqliteTransactionRunner {

    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    public interface SqlConsumer {
        void accept(Connection connection) throws SQLException;
    }

    private final DataSource dataSource;
    private final ReentrantLock writeLock = new ReentrantLock(true);

    public SqliteTransactionRunner(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void initializeSchema() {
        String schemaSql = loadSchemaSql();
        inWriteTransaction(conn -> {
            try (Statement stmt = conn.createStatement()) {
                for (String rawStatement : schemaSql.split(";")) {
                    String trimmed = rawStatement.trim();
                    if (!trimmed.isEmpty()) {
                        stmt.execute(trimmed);
                    }
                }
            }
        });
    }

    public <T> T inReadOnly(SqlFunction<T> action) {
        try (Connection conn = openConfiguredConnection()) {
            return action.apply(conn);
        } catch (SQLException e) {
            throw new SqliteDataAccessException("SQLite read failed", e);
        }
    }

    public void inWriteTransaction(SqlConsumer action) {
        inWriteTransaction(conn -> {
            action.accept(conn);
            return null;
        }, null);
    }

    public <T> T inWriteTransaction(SqlFunction<T> action) {
        return inWriteTransaction(action, null);
    }

    public <T> T inWriteTransaction(SqlFunction<T> action, Runnable afterCommitHook) {
        writeLock.lock();
        try {
            T result;
            try (Connection conn = openConfiguredConnection()) {
                conn.setAutoCommit(false);
                try {
                    result = action.apply(conn);
                    conn.commit();
                } catch (SQLException | RuntimeException ex) {
                    try {
                        conn.rollback();
                    } catch (SQLException suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                    if (ex instanceof SQLException sqlEx) {
                        throw new SqliteDataAccessException("SQLite write transaction failed", sqlEx);
                    }
                    throw (RuntimeException) ex;
                }
            } catch (SQLException e) {
                throw new SqliteDataAccessException("SQLite write transaction connection error", e);
            }
            if (afterCommitHook != null) {
                afterCommitHook.run();
            }
            return result;
        } finally {
            writeLock.unlock();
        }
    }

    private Connection openConfiguredConnection() throws SQLException {
        Connection conn = dataSource.getConnection();
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA journal_mode = WAL");
            stmt.execute("PRAGMA synchronous = NORMAL");
            stmt.execute("PRAGMA foreign_keys = ON");
            stmt.execute("PRAGMA busy_timeout = 5000");
        }
        return conn;
    }

    private String loadSchemaSql() {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("db/schema.sql")) {
            if (is == null) {
                throw new IllegalStateException("Classpath resource db/schema.sql not found");
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read db/schema.sql", e);
        }
    }

    public static class SqliteDataAccessException extends RuntimeException {
        public SqliteDataAccessException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
