package com.edgeguard.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ModelValidationTest {

    private static final Instant NOW = Instant.parse("2026-12-04T02:00:00Z");

    @Test
    void vibrationReadingValidatesArguments() {
        assertThrows(IllegalArgumentException.class, () -> new VibrationReading(-1, 0.1, 0.2, NOW));
        assertThrows(IllegalArgumentException.class, () -> new VibrationReading(10, -0.1, 0.2, NOW));
        assertThrows(IllegalArgumentException.class, () -> new VibrationReading(10, Double.NaN, 0.2, NOW));
        assertThrows(IllegalArgumentException.class, () -> new VibrationReading(10, 0.1, Double.POSITIVE_INFINITY, NOW));
        assertThrows(NullPointerException.class, () -> new VibrationReading(10, 0.1, 0.2, null));
    }

    @Test
    void classificationEventSupportsDeferredSeverityAssignment() {
        ClassificationEvent initial = new ClassificationEvent(100L, VibrationClass.ABNORMAL, NOW);
        assertFalse(initial.hasSeverityScore());
        assertNull(initial.severityScore());

        ClassificationEvent scored = initial.withSeverityScore(0.92);
        assertTrue(scored.hasSeverityScore());
        assertEquals(0.92, scored.severityScore());
        assertFalse(initial.hasSeverityScore());
    }

    @Test
    void classificationEventValidatesArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationEvent(-1, VibrationClass.NORMAL, NOW));
        assertThrows(NullPointerException.class,
                () -> new ClassificationEvent(10, null, NOW));
        assertThrows(NullPointerException.class,
                () -> new ClassificationEvent(10, VibrationClass.NORMAL, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationEvent(10, VibrationClass.NORMAL, NOW, -0.5));
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationEvent(10, VibrationClass.NORMAL, NOW, Double.NaN));
    }

    @Test
    void telemetryPacketRequiresMatchingTimestamps() {
        VibrationReading reading = new VibrationReading(100L, 0.1, 0.2, NOW);
        ClassificationEvent mismatched = new ClassificationEvent(200L, VibrationClass.NORMAL, NOW);

        assertThrows(NullPointerException.class, () -> new TelemetryPacket(null, mismatched));
        assertThrows(NullPointerException.class, () -> new TelemetryPacket(reading, null));
        assertThrows(IllegalArgumentException.class, () -> new TelemetryPacket(reading, mismatched));
    }
}

