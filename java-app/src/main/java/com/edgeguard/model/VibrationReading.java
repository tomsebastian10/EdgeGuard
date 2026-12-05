package com.edgeguard.model;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable window-level vibration features for a single 32-sample ESP32 inference window.
 */
public record VibrationReading(
        long timeMs,
        double accStd,
        double gyroStd,
        Instant receivedAt
) implements Serializable {
    private static final long serialVersionUID = 1L;
    public VibrationReading {
        if (timeMs < 0) {
            throw new IllegalArgumentException("timeMs must be non-negative: " + timeMs);
        }
        if (!Double.isFinite(accStd) || accStd < 0.0) {
            throw new IllegalArgumentException("accStd must be finite and non-negative: " + accStd);
        }
        if (!Double.isFinite(gyroStd) || gyroStd < 0.0) {
            throw new IllegalArgumentException("gyroStd must be finite and non-negative: " + gyroStd);
        }
        Objects.requireNonNull(receivedAt, "receivedAt must not be null");
    }
}

