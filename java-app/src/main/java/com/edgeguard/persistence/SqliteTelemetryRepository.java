package com.edgeguard.persistence;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * SQLite JDBC implementation of {@link TelemetryRepository}.
 * Persists {@link VibrationReading} and {@link ClassificationEvent} pairs atomically
 * using explicit transactions and parameterized {@link PreparedStatement}s.
 */
public final class SqliteTelemetryRepository implements TelemetryRepository {

    private static final String INSERT_READING_SQL = """
            INSERT INTO vibration_readings (time_ms, acc_std, gyro_std, received_at)
            VALUES (?, ?, ?, ?)
            """;

    private static final String INSERT_EVENT_SQL = """
            INSERT INTO classification_events (reading_id, time_ms, pred_id, label, severity_score, received_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_RECENT_READINGS_SQL = """
            SELECT time_ms, acc_std, gyro_std, received_at
            FROM vibration_readings
            ORDER BY reading_id DESC
            LIMIT ?
            """;

    private static final String SELECT_TOP_SEVERITY_EVENTS_SQL = """
            SELECT time_ms, pred_id, severity_score, received_at
            FROM classification_events
            ORDER BY severity_score DESC, time_ms DESC, event_id DESC
            LIMIT ?
            """;

    private static final String SELECT_CLASSIFICATION_COUNTS_SQL = """
            SELECT pred_id, COUNT(*) AS event_count
            FROM classification_events
            GROUP BY pred_id
            """;

    private final SqliteConnectionProvider connectionProvider;

    public SqliteTelemetryRepository(SqliteConnectionProvider connectionProvider) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider must not be null");
    }

    @Override
    public void save(TelemetryPacket packet) {
        Objects.requireNonNull(packet, "packet must not be null");
        VibrationReading reading = packet.reading();
        ClassificationEvent event = packet.event();
        if (!event.hasSeverityScore()) {
            throw new IllegalArgumentException(
                    "ClassificationEvent must have a calculated severity score before persistence");
        }

        try (Connection connection = connectionProvider.getConnection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                long readingId = insertReading(connection, reading);
                insertClassificationEvent(connection, readingId, event);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackEx) {
                    e.addSuppressed(rollbackEx);
                }
                if (e instanceof PersistenceException pe) {
                    throw pe;
                }
                throw new PersistenceException("Failed to persist telemetry packet; transaction rolled back", e);
            } finally {
                connection.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new PersistenceException("Database connection error while saving telemetry packet", e);
        }
    }

    @Override
    public List<VibrationReading> findRecentReadings(int limit) {
        validateLimit(limit);
        List<VibrationReading> readings = new ArrayList<>();
        try (Connection connection = connectionProvider.getConnection();
             PreparedStatement stmt = connection.prepareStatement(SELECT_RECENT_READINGS_SQL)) {
            stmt.setInt(1, limit);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    readings.add(new VibrationReading(
                            rs.getLong("time_ms"),
                            rs.getDouble("acc_std"),
                            rs.getDouble("gyro_std"),
                            Instant.parse(rs.getString("received_at"))
                    ));
                }
            }
            return List.copyOf(readings);
        } catch (SQLException e) {
            throw new PersistenceException("Failed to query recent vibration readings", e);
        }
    }

    @Override
    public List<ClassificationEvent> findTopSeverityEvents(int limit) {
        validateLimit(limit);
        List<ClassificationEvent> events = new ArrayList<>();
        try (Connection connection = connectionProvider.getConnection();
             PreparedStatement stmt = connection.prepareStatement(SELECT_TOP_SEVERITY_EVENTS_SQL)) {
            stmt.setInt(1, limit);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    int predId = rs.getInt("pred_id");
                    VibrationClass vibrationClass = VibrationClass.fromId(predId)
                            .orElseThrow(() -> new PersistenceException("Unknown pred_id in database: " + predId));
                    events.add(new ClassificationEvent(
                            rs.getLong("time_ms"),
                            vibrationClass,
                            Instant.parse(rs.getString("received_at")),
                            rs.getDouble("severity_score")
                    ));
                }
            }
            return List.copyOf(events);
        } catch (SQLException e) {
            throw new PersistenceException("Failed to query top-severity classification events", e);
        }
    }

    @Override
    public Map<VibrationClass, Long> getClassificationCounts() {
        EnumMap<VibrationClass, Long> counts = new EnumMap<>(VibrationClass.class);
        for (VibrationClass vc : VibrationClass.values()) {
            counts.put(vc, 0L);
        }

        try (Connection connection = connectionProvider.getConnection();
             PreparedStatement stmt = connection.prepareStatement(SELECT_CLASSIFICATION_COUNTS_SQL);
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                int predId = rs.getInt("pred_id");
                VibrationClass vibrationClass = VibrationClass.fromId(predId)
                        .orElseThrow(() -> new PersistenceException("Unknown pred_id in database: " + predId));
                counts.put(vibrationClass, rs.getLong("event_count"));
            }
            return Collections.unmodifiableMap(counts);
        } catch (SQLException e) {
            throw new PersistenceException("Failed to query classification counts", e);
        }
    }

    private static long insertReading(Connection connection, VibrationReading reading) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(
                INSERT_READING_SQL, Statement.RETURN_GENERATED_KEYS)) {
            stmt.setLong(1, reading.timeMs());
            stmt.setDouble(2, reading.accStd());
            stmt.setDouble(3, reading.gyroStd());
            stmt.setString(4, reading.receivedAt().toString());
            stmt.executeUpdate();

            try (ResultSet keys = stmt.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new PersistenceException("SQLite did not return a generated reading_id");
                }
                return keys.getLong(1);
            }
        }
    }

    private static void insertClassificationEvent(
            Connection connection, long readingId, ClassificationEvent event) throws SQLException {
        try (PreparedStatement stmt = connection.prepareStatement(INSERT_EVENT_SQL)) {
            stmt.setLong(1, readingId);
            stmt.setLong(2, event.timeMs());
            stmt.setInt(3, event.vibrationClass().id());
            stmt.setString(4, event.vibrationClass().label());
            stmt.setDouble(5, event.severityScore());
            stmt.setString(6, event.receivedAt().toString());
            stmt.executeUpdate();
        }
    }

    private static void validateLimit(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }
    }
}

