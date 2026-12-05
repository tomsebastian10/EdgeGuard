package com.edgeguard.web;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.rmi.DashboardSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonSerializerTest {

    private static final Instant NOW = Instant.parse("2026-12-05T02:40:00Z");

    @Test
    void serializesReadingEventCountsAndSnapshot() {
        VibrationReading reading = new VibrationReading(1000L, 0.14, 10.5, NOW);
        ClassificationEvent scored = new ClassificationEvent(1000L, VibrationClass.ABNORMAL, NOW, 63.3);
        ClassificationEvent unscored = new ClassificationEvent(2000L, VibrationClass.NORMAL, NOW);

        String readingJson = JsonSerializer.toJson(reading);
        assertTrue(readingJson.contains("\"timeMs\":1000"));
        assertTrue(readingJson.contains("\"accStd\":0.14"));
        assertTrue(readingJson.contains("\"gyroStd\":10.5"));
        assertTrue(readingJson.contains("\"receivedAt\":\"2026-12-05T02:40:00Z\""));

        String scoredJson = JsonSerializer.toJson(scored);
        assertTrue(scoredJson.contains("\"vibrationClass\":\"ABNORMAL\""));
        assertTrue(scoredJson.contains("\"classId\":2"));
        assertTrue(scoredJson.contains("\"label\":\"abnormal\""));
        assertTrue(scoredJson.contains("\"severityScore\":63.3"));

        String unscoredJson = JsonSerializer.toJson(unscored);
        assertTrue(unscoredJson.contains("\"severityScore\":null"));

        String countsJson = JsonSerializer.toJson(Map.of(VibrationClass.ABNORMAL, 3L));
        assertEquals("{\"BASELINE\":0,\"NORMAL\":0,\"ABNORMAL\":3}", countsJson);

        MotorProtectionStatus motor = new MotorProtectionStatus(
                MotorStatus.RUNNING, ProtectionState.WARNING, 95, false);
        DashboardSnapshot snapshot = new DashboardSnapshot(
                List.of(reading),
                List.of(scored),
                Map.of(VibrationClass.ABNORMAL, 1L),
                scored,
                motor,
                NOW
        );
        String snapshotJson = JsonSerializer.toJson(snapshot);
        assertTrue(snapshotJson.contains("\"latestEvent\":{"));
        assertTrue(snapshotJson.contains("\"latestMotorStatus\":{\"motorStatus\":\"RUNNING\",\"protectionState\":\"WARNING\",\"pwm\":95,\"latched\":false}"));
        assertTrue(snapshotJson.contains("\"latestMotorStatusUpdatedAt\":\"2026-12-05T02:40:00Z\""));
        assertTrue(snapshotJson.contains("\"recentReadings\":[{"));
        assertTrue(snapshotJson.contains("\"topSeverityEvents\":[{"));
        assertTrue(snapshotJson.contains("\"classificationCounts\":{\"BASELINE\":0,\"NORMAL\":0,\"ABNORMAL\":1}"));

        DashboardSnapshot withoutMotor = new DashboardSnapshot(
                List.of(reading),
                List.of(scored),
                Map.of(VibrationClass.ABNORMAL, 1L),
                scored
        );
        String withoutMotorJson = JsonSerializer.toJson(withoutMotor);
        assertTrue(withoutMotorJson.contains("\"latestMotorStatus\":null"));
        assertTrue(withoutMotorJson.contains("\"latestMotorStatusUpdatedAt\":null"));
    }

    @Test
    void escapesJsonErrorStringsSafely() {
        String json = JsonSerializer.error("Bad \"param\"\nline\\1");
        assertEquals("{\"error\":\"Bad \\\"param\\\"\\nline\\\\1\"}", json);
    }

    @Test
    void serializesAcceptedAndRejectedCommandAck() {
        MotorProtectionStatus status = new MotorProtectionStatus(
                MotorStatus.RUNNING, ProtectionState.NORMAL, 180, false);
        CommandAck ack = new CommandAck(9L, true, "ok", status, 180);
        assertEquals(
                "{\"seq\":9,\"accepted\":true,\"reason\":\"ok\",\"requestedPwm\":180,"
                        + "\"motorStatus\":{\"motorStatus\":\"RUNNING\",\"protectionState\":\"NORMAL\",\"pwm\":180,\"latched\":false}}",
                JsonSerializer.toJson(ack));

        MotorProtectionStatus latched = new MotorProtectionStatus(
                MotorStatus.OFF, ProtectionState.ABNORMAL, 0, true);
        CommandAck rejected = new CommandAck(10L, false, "latched", latched, 150);
        assertEquals(
                "{\"seq\":10,\"accepted\":false,\"reason\":\"latched\",\"requestedPwm\":150,"
                        + "\"motorStatus\":{\"motorStatus\":\"OFF\",\"protectionState\":\"ABNORMAL\",\"pwm\":0,\"latched\":true}}",
                JsonSerializer.toJson(rejected));
    }
}

