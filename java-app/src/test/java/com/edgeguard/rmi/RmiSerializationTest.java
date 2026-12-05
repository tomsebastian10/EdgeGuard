package com.edgeguard.rmi;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RmiSerializationTest {

    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    @Test
    void roundTripsVibrationReading() throws Exception {
        VibrationReading original = new VibrationReading(1234L, 0.14, 10.5, NOW);
        VibrationReading restored = roundTrip(original, VibrationReading.class);
        assertEquals(original, restored);
    }

    @Test
    void roundTripsUnscoredAndScoredClassificationEvent() throws Exception {
        ClassificationEvent unscored = new ClassificationEvent(1234L, VibrationClass.NORMAL, NOW);
        assertEquals(unscored, roundTrip(unscored, ClassificationEvent.class));

        ClassificationEvent scored = unscored.withSeverityScore(23.3);
        assertEquals(scored, roundTrip(scored, ClassificationEvent.class));
    }

    @Test
    void roundTripsTelemetryPacket() throws Exception {
        VibrationReading reading = new VibrationReading(5000L, 0.45, 18.2, NOW);
        ClassificationEvent event = new ClassificationEvent(5000L, VibrationClass.ABNORMAL, NOW, 77.2);
        MotorProtectionStatus motor = new MotorProtectionStatus(
                MotorStatus.OFF, ProtectionState.ABNORMAL, 0, true);
        TelemetryPacket original = new TelemetryPacket(reading, event, motor);

        TelemetryPacket restored = roundTrip(original, TelemetryPacket.class);
        assertEquals(original, restored);
        assertEquals(motor, restored.motorStatus());
    }

    @Test
    void roundTripsDashboardSnapshotWithDataAndWithEmptyState() throws Exception {
        VibrationReading r1 = new VibrationReading(1000L, 0.01, 0.2, NOW);
        VibrationReading r2 = new VibrationReading(2000L, 0.42, 14.0, NOW.plusMillis(1000));
        ClassificationEvent e2 = new ClassificationEvent(2000L, VibrationClass.ABNORMAL, NOW.plusMillis(1000), 72.4);
        MotorProtectionStatus motor = new MotorProtectionStatus(
                MotorStatus.RUNNING, ProtectionState.WARNING, 95, false);

        DashboardSnapshot populated = new DashboardSnapshot(
                List.of(r1, r2),
                List.of(e2),
                Map.of(VibrationClass.BASELINE, 1L, VibrationClass.ABNORMAL, 1L),
                e2,
                motor,
                NOW.plusMillis(1000)
        );
        DashboardSnapshot restoredPopulated = roundTrip(populated, DashboardSnapshot.class);
        assertEquals(populated, restoredPopulated);
        assertEquals(motor, restoredPopulated.latestMotorStatus());
        assertEquals(NOW.plusMillis(1000), restoredPopulated.latestMotorStatusUpdatedAt());
        assertEquals(0L, restoredPopulated.classificationCounts().get(VibrationClass.NORMAL));

        DashboardSnapshot empty = new DashboardSnapshot(List.of(), List.of(), Map.of(), null);
        DashboardSnapshot restoredEmpty = roundTrip(empty, DashboardSnapshot.class);
        assertEquals(empty, restoredEmpty);
        assertNull(restoredEmpty.latestEvent());
        assertNull(restoredEmpty.latestMotorStatus());
        assertNull(restoredEmpty.latestMotorStatusUpdatedAt());
        assertEquals(0L, restoredEmpty.classificationCounts().get(VibrationClass.BASELINE));
    }

    @Test
    void roundTripsMotorCommandAndCommandAck() throws Exception {
        MotorCommand start = MotorCommand.start(1L);
        MotorCommand stop = MotorCommand.stop(2L);
        MotorCommand setPwm = MotorCommand.setPwm(3L, 180);

        assertEquals(start, roundTrip(start, MotorCommand.class));
        assertEquals(stop, roundTrip(stop, MotorCommand.class));
        assertEquals(setPwm, roundTrip(setPwm, MotorCommand.class));

        CommandAck ack = new CommandAck(
                3L,
                true,
                "ok",
                new MotorProtectionStatus(MotorStatus.RUNNING, ProtectionState.NORMAL, 180, false),
                180
        );
        assertEquals(ack, roundTrip(ack, CommandAck.class));
    }

    private static <T> T roundTrip(T value, Class<T> type) throws IOException, ClassNotFoundException {
        byte[] bytes;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(value);
            bytes = baos.toByteArray();
        }
        try (ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
             ObjectInputStream ois = new ObjectInputStream(bais)) {
            return type.cast(ois.readObject());
        }
    }
}

