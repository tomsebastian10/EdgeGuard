package com.edgeguard.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Provides SQLite JDBC connections with foreign-key enforcement enabled and manages
 * idempotent schema initialization.
 */
public final class SqliteConnectionProvider {

    private static final String CREATE_VIBRATION_READINGS_SQL = """
            CREATE TABLE IF NOT EXISTS vibration_readings (
                reading_id INTEGER PRIMARY KEY AUTOINCREMENT,
                time_ms INTEGER NOT NULL CHECK (time_ms >= 0),
                acc_std REAL NOT NULL CHECK (acc_std >= 0.0),
                gyro_std REAL NOT NULL CHECK (gyro_std >= 0.0),
                received_at TEXT NOT NULL
            )
            """;

    private static final String CREATE_CLASSIFICATION_EVENTS_SQL = """
            CREATE TABLE IF NOT EXISTS classification_events (
                event_id INTEGER PRIMARY KEY AUTOINCREMENT,
                reading_id INTEGER NOT NULL UNIQUE,
                time_ms INTEGER NOT NULL CHECK (time_ms >= 0),
                pred_id INTEGER NOT NULL CHECK (pred_id IN (0, 1, 2)),
                label TEXT NOT NULL CHECK (label IN ('baseline', 'normal', 'abnormal')),
                severity_score REAL NOT NULL CHECK (severity_score >= 0.0),
                received_at TEXT NOT NULL,
                FOREIGN KEY (reading_id) REFERENCES vibration_readings(reading_id)
            )
            """;

    private static final String CREATE_EVENTS_SEVERITY_INDEX_SQL = """
            CREATE INDEX IF NOT EXISTS idx_classification_events_severity
            ON classification_events (severity_score DESC, time_ms DESC)
            """;

    private final String jdbcUrl;

    public SqliteConnectionProvider() {
        this(resolveDefaultDatabasePath());
    }

    public SqliteConnectionProvider(Path databasePath) {
        Objects.requireNonNull(databasePath, "databasePath must not be null");
        Path normalized = databasePath.toAbsolutePath().normalize();
        createParentDirectories(normalized);
        this.jdbcUrl = "jdbc:sqlite:" + normalized;
    }

    public SqliteConnectionProvider(String jdbcUrl) {
        Objects.requireNonNull(jdbcUrl, "jdbcUrl must not be null");
        if (jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        this.jdbcUrl = jdbcUrl;
    }

    /**
     * Opens a new SQLite JDBC connection with {@code PRAGMA foreign_keys = ON} enforced.
     */
    public Connection getConnection() throws SQLException {
        Connection connection = DriverManager.getConnection(jdbcUrl);
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    /**
     * Safely and idempotently creates the EdgeGuard SQLite schema.
     */
    public void initializeSchema() {
        try (Connection connection = getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(CREATE_VIBRATION_READINGS_SQL);
            statement.execute(CREATE_CLASSIFICATION_EVENTS_SQL);
            statement.execute(CREATE_EVENTS_SEVERITY_INDEX_SQL);
        } catch (SQLException e) {
            throw new PersistenceException("Failed to initialize SQLite schema for " + jdbcUrl, e);
        }
    }

    public String getJdbcUrl() {
        return jdbcUrl;
    }

    public static Path resolveDefaultDatabasePath() {
        if (Files.isDirectory(Path.of("java-app"))) {
            return Path.of("java-app", "data", "edgeguard.db");
        }
        return Path.of("data", "edgeguard.db");
    }

    private static void createParentDirectories(Path databaseFile) {
        Path parent = databaseFile.getParent();
        if (parent != null) {
            try {
                Files.createDirectories(parent);
            } catch (IOException e) {
                throw new PersistenceException("Failed to create database directory: " + parent, e);
            }
        }
    }
}

