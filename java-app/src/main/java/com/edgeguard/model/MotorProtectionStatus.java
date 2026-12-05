package com.edgeguard.model;

import java.io.Serializable;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable motor-protection controller status reported by the ESP32 node.
 */
public record MotorProtectionStatus(
        MotorStatus motorStatus,
        ProtectionState protectionState,
        int pwm,
        boolean latched
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public MotorProtectionStatus {
        Objects.requireNonNull(motorStatus, "motorStatus must not be null");
        Objects.requireNonNull(protectionState, "protectionState must not be null");
        if (pwm < 0 || pwm > 255) {
            throw new IllegalArgumentException("pwm must be between 0 and 255: " + pwm);
        }
    }

    public enum MotorStatus {
        RUNNING,
        OFF;

        public static Optional<MotorStatus> fromString(String raw) {
            if (raw == null) {
                return Optional.empty();
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (MotorStatus value : values()) {
                if (value.name().equals(normalized)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }

    public enum ProtectionState {
        NORMAL,
        WARNING,
        ABNORMAL,
        SENSOR_FAULT;

        public static Optional<ProtectionState> fromString(String raw) {
            if (raw == null) {
                return Optional.empty();
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (ProtectionState value : values()) {
                if (value.name().equals(normalized)) {
                    return Optional.of(value);
                }
            }
            return Optional.empty();
        }
    }
}

