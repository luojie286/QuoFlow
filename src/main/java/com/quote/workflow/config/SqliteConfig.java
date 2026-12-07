package com.quote.workflow.config;

import com.quote.workflow.storage.SqliteTransactionRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

@Configuration
public class SqliteConfig {

    public static DataSource createSqliteDataSource(Path sqlitePath) {
        Path normalized = sqlitePath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create SQLite parent directory: " + parent, e);
            }
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
        config.enforceForeignKeys(true);
        config.setBusyTimeout(5000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);

        SQLiteDataSource dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + normalized);
        return dataSource;
    }

    @Bean
    public DataSource dataSource(AppProperties appProperties) {
        return createSqliteDataSource(appProperties.resolveSqlitePath());
    }

    @Bean
    public SqliteTransactionRunner sqliteTransactionRunner(DataSource dataSource) {
        SqliteTransactionRunner runner = new SqliteTransactionRunner(dataSource);
        runner.initializeSchema();
        return runner;
    }
}
