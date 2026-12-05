package com.edgeguard.model;

import java.io.Serializable;
import java.util.Objects;

/**
 * Immutable telemetry packet pairing a window's vibration features with its TinyML classification
 * and optional ESP32 motor-protection status.
 */
public record TelemetryPacket(
        VibrationReading reading,
        ClassificationEvent event,
        MotorProtectionStatus motorStatus
) implements Serializable {
    private static final long serialVersionUID = 1L;
    public TelemetryPacket {
        Objects.requireNonNull(reading, "reading must not be null");
        Objects.requireNonNull(event, "event must not be null");
        if (reading.timeMs() != event.timeMs()) {
            throw new IllegalArgumentException(
                    "reading.timeMs (" + reading.timeMs() + ") must match event.timeMs (" + event.timeMs() + ")");
        }
    }

    public TelemetryPacket(VibrationReading reading, ClassificationEvent event) {
        this(reading, event, null);
    }
}

