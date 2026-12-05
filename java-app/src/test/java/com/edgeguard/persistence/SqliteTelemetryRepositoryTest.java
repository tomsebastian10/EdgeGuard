package com.edgeguard.persistence;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SqliteTelemetryRepositoryTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-04T02:00:00Z");

    @TempDir
    Path tempDir;

    private Path dbPath;
    private SqliteConnectionProvider connectionProvider;
    private SqliteTelemetryRepository repository;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("nested/edgeguard-test.db");
        connectionProvider = new SqliteConnectionProvider(dbPath);
        connectionProvider.initializeSchema();
        repository = new SqliteTelemetryRepository(connectionProvider);
    }

    private static TelemetryPacket scoredPacket(
            long timeMs, VibrationClass vc, double accStd, double gyroStd, double severityScore) {
        Instant ts = BASE_TIME.plusMillis(timeMs);
        return new TelemetryPacket(
                new VibrationReading(timeMs, accStd, gyroStd, ts),
                new ClassificationEvent(timeMs, vc, ts, severityScore)
        );
    }

    @Test
    void initializesSchemaIdempotentlyAndEnablesForeignKeys() throws SQLException {
        assertTrue(Files.exists(dbPath.getParent()));
        assertDoesNotThrow(() -> connectionProvider.initializeSchema());

        try (Connection conn = connectionProvider.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA foreign_keys")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    void savesReadingAndScoredEventAtomically() throws SQLException {
        TelemetryPacket packet = scoredPacket(1000L, VibrationClass.ABNORMAL, 0.45, 12.3, 71.3);
        repository.save(packet);

        List<VibrationReading> readings = repository.findRecentReadings(10);
        assertEquals(1, readings.size());
        assertEquals(packet.reading(), readings.get(0));

        List<ClassificationEvent> events = repository.findTopSeverityEvents(10);
        assertEquals(1, events.size());
        assertEquals(packet.event(), events.get(0));
        assertEquals(71.3, events.get(0).severityScore(), 1e-9);

        try (Connection conn = connectionProvider.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT r.reading_id, e.reading_id
                     FROM vibration_readings r
                     JOIN classification_events e ON r.reading_id = e.reading_id
                     """)) {
            assertTrue(rs.next());
            assertEquals(rs.getLong(1), rs.getLong(2));
        }
    }

    @Test
    void enforcesForeignKeyConstraintOnClassificationEvents() throws SQLException {
        try (Connection conn = connectionProvider.getConnection();
             Statement stmt = conn.createStatement()) {
            assertThrows(SQLException.class, () -> stmt.executeUpdate("""
                    INSERT INTO classification_events
                        (reading_id, time_ms, pred_id, label, severity_score, received_at)
                    VALUES (99999, 1000, 0, 'baseline', 1.0, '2026-12-04T02:00:00Z')
                    """));
        }
    }

    @Test
    void rejectsPacketWithoutSeverityScore() {
        Instant ts = BASE_TIME;
        TelemetryPacket unscored = new TelemetryPacket(
                new VibrationReading(500L, 0.1, 0.2, ts),
                new ClassificationEvent(500L, VibrationClass.NORMAL, ts)
        );

        assertThrows(IllegalArgumentException.class, () -> repository.save(unscored));
        assertTrue(repository.findRecentReadings(10).isEmpty());
        assertTrue(repository.findTopSeverityEvents(10).isEmpty());
    }

    @Test
    void rollsBackReadingInsertWhenEventInsertFails() throws SQLException {
        try (Connection conn = connectionProvider.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TRIGGER fail_event_insert
                    BEFORE INSERT ON classification_events
                    BEGIN
                        SELECT RAISE(ABORT, 'simulated event insert failure');
                    END;
                    """);
        }

        TelemetryPacket packet = scoredPacket(2000L, VibrationClass.ABNORMAL, 0.5, 10.0, 70.0);
        assertThrows(PersistenceException.class, () -> repository.save(packet));

        assertTrue(repository.findRecentReadings(10).isEmpty(),
                "vibration_readings insert should have been rolled back");
        assertTrue(repository.findTopSeverityEvents(10).isEmpty());
    }

    @Test
    void retrievesRecentReadingsTopSeverityEventsAndCounts() {
        Map<VibrationClass, Long> emptyCounts = repository.getClassificationCounts();
        assertEquals(0L, emptyCounts.get(VibrationClass.BASELINE));
        assertEquals(0L, emptyCounts.get(VibrationClass.NORMAL));
        assertEquals(0L, emptyCounts.get(VibrationClass.ABNORMAL));

        repository.save(scoredPacket(100L, VibrationClass.BASELINE, 0.01, 0.1, 0.3));
        repository.save(scoredPacket(200L, VibrationClass.NORMAL, 0.05, 1.0, 12.0));
        repository.save(scoredPacket(300L, VibrationClass.ABNORMAL, 0.40, 15.0, 73.0));
        repository.save(scoredPacket(400L, VibrationClass.NORMAL, 0.06, 1.2, 12.4));

        List<VibrationReading> recent = repository.findRecentReadings(2);
        assertEquals(2, recent.size());
        assertEquals(400L, recent.get(0).timeMs());
        assertEquals(300L, recent.get(1).timeMs());

        List<ClassificationEvent> top = repository.findTopSeverityEvents(2);
        assertEquals(2, top.size());
        assertEquals(VibrationClass.ABNORMAL, top.get(0).vibrationClass());
        assertEquals(73.0, top.get(0).severityScore(), 1e-9);
        assertEquals(12.4, top.get(1).severityScore(), 1e-9);

        Map<VibrationClass, Long> counts = repository.getClassificationCounts();
        assertEquals(1L, counts.get(VibrationClass.BASELINE));
        assertEquals(2L, counts.get(VibrationClass.NORMAL));
        assertEquals(1L, counts.get(VibrationClass.ABNORMAL));

        assertThrows(IllegalArgumentException.class, () -> repository.findRecentReadings(0));
        assertThrows(IllegalArgumentException.class, () -> repository.findTopSeverityEvents(-1));
    }
}

