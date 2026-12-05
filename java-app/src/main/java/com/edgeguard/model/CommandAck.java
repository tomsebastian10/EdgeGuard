package com.edgeguard.model;

import java.io.Serializable;
import java.util.Objects;

/**
 * Immutable ESP32 acknowledgement for a {@link MotorCommand}, correlated by {@code seq}.
 */
public record CommandAck(
        long seq,
        boolean accepted,
        String reason,
        MotorProtectionStatus motorStatus,
        int requestedPwm
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public CommandAck {
        if (seq <= 0) {
            throw new IllegalArgumentException("seq must be positive: " + seq);
        }
        Objects.requireNonNull(reason, "reason must not be null");
        if (reason.isBlank()) {
            throw new IllegalArgumentException("reason must not be blank");
        }
        reason = reason.trim();
        Objects.requireNonNull(motorStatus, "motorStatus must not be null");
        if (requestedPwm < 0 || requestedPwm > 255) {
            throw new IllegalArgumentException("requestedPwm must be between 0 and 255: " + requestedPwm);
        }
    }
}
