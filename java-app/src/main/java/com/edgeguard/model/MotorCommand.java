package com.edgeguard.model;

import java.io.Serializable;
import java.util.Objects;

/**
 * Immutable motor control command sent from the Java backend to the ESP32 over TCP.
 */
public record MotorCommand(
        long seq,
        CommandType type,
        Integer pwm
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public enum CommandType {
        START,
        STOP,
        SET_PWM
    }

    public MotorCommand {
        if (seq <= 0) {
            throw new IllegalArgumentException("seq must be positive: " + seq);
        }
        Objects.requireNonNull(type, "type must not be null");
        if (type == CommandType.SET_PWM) {
            if (pwm == null || pwm < 0 || pwm > 255) {
                throw new IllegalArgumentException("SET_PWM requires pwm between 0 and 255: " + pwm);
            }
        } else if (pwm != null) {
            throw new IllegalArgumentException(type + " command must not specify pwm");
        }
    }

    public static MotorCommand start(long seq) {
        return new MotorCommand(seq, CommandType.START, null);
    }

    public static MotorCommand stop(long seq) {
        return new MotorCommand(seq, CommandType.STOP, null);
    }

    public static MotorCommand setPwm(long seq, int pwm) {
        return new MotorCommand(seq, CommandType.SET_PWM, pwm);
    }

    /**
     * Formats this command as a newline-delimited TCP wire frame.
     */
    public String toWireLine() {
        return switch (type) {
            case START -> "CMD," + seq + ",START\n";
            case STOP -> "CMD," + seq + ",STOP\n";
            case SET_PWM -> "CMD," + seq + ",SET_PWM," + pwm + "\n";
        };
    }
}
