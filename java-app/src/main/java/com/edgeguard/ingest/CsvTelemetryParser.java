package com.edgeguard.ingest;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;

/**
 * Parses newline-delimited ESP32 TinyML CSV frames of the form:
 * {@code time_ms,pred_id,label,acc_std,gyro_std[,motor_status,protection_state,pwm,latched]}.
 *
 * <p>Parsing intentionally leaves {@link ClassificationEvent#severityScore()} unassigned
 * so severity scoring remains decoupled in the analytics layer.
 */
public final class CsvTelemetryParser implements TelemetryParser {

    private static final int BASE_COLUMNS = 5;
    private static final int EXTENDED_COLUMNS = 9;
    private static final int STATUS_COLUMNS = 6;

    private final Clock clock;

    public CsvTelemetryParser() {
        this(Clock.systemUTC());
    }

    public CsvTelemetryParser(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public TelemetryPacket parse(String rawLine) throws TelemetryParseException {
        if (rawLine == null || rawLine.isBlank()) {
            throw new TelemetryParseException("Telemetry line must not be null or blank");
        }

        String sanitized = rawLine.endsWith("\r")
                ? rawLine.substring(0, rawLine.length() - 1)
                : rawLine;

        String[] tokens = sanitized.split(",", -1);
        if (tokens.length != BASE_COLUMNS && tokens.length != EXTENDED_COLUMNS) {
            throw new TelemetryParseException(
                    "Expected " + BASE_COLUMNS + " or " + EXTENDED_COLUMNS
                            + " CSV columns but found " + tokens.length);
        }

        for (int i = 0; i < tokens.length; i++) {
            tokens[i] = tokens[i].trim();
            if (tokens[i].isEmpty()) {
                throw new TelemetryParseException("CSV column at index " + i + " must not be empty");
            }
        }

        long timeMs = parseNonNegativeLong(tokens[0], "time_ms");
        int predId = parseInt(tokens[1], "pred_id");
        VibrationClass classById = VibrationClass.fromId(predId)
                .orElseThrow(() -> new TelemetryParseException("Unknown pred_id: " + predId));

        VibrationClass classByLabel = VibrationClass.fromLabel(tokens[2])
                .orElseThrow(() -> new TelemetryParseException("Unknown label: '" + tokens[2] + "'"));

        if (classById != classByLabel) {
            throw new TelemetryParseException(
                    "Mismatched pred_id (" + predId + ") and label ('" + tokens[2] + "')");
        }

        double accStd = parseNonNegativeFiniteDouble(tokens[3], "acc_std");
        double gyroStd = parseNonNegativeFiniteDouble(tokens[4], "gyro_std");

        Instant receivedAt = Instant.now(clock);
        VibrationReading reading = new VibrationReading(timeMs, accStd, gyroStd, receivedAt);
        ClassificationEvent event = new ClassificationEvent(timeMs, classById, receivedAt);

        MotorProtectionStatus motorProtection = null;
        if (tokens.length == EXTENDED_COLUMNS) {
            MotorStatus motorStatus = MotorStatus.fromString(tokens[5])
                    .orElseThrow(() -> new TelemetryParseException("Unknown motor_status: '" + tokens[5] + "'"));
            ProtectionState protectionState = ProtectionState.fromString(tokens[6])
                    .orElseThrow(() -> new TelemetryParseException("Unknown protection_state: '" + tokens[6] + "'"));
            int pwm = parsePwm(tokens[7]);
            boolean latched = parseLatched(tokens[8]);
            motorProtection = new MotorProtectionStatus(motorStatus, protectionState, pwm, latched);
        }

        return new TelemetryPacket(reading, event, motorProtection);
    }

    /**
     * Returns {@code true} if the frame is an out-of-window {@code STATUS,...} frame.
     */
    public boolean isStatusFrame(String rawLine) {
        if (rawLine == null) {
            return false;
        }
        return rawLine.trim().startsWith("STATUS,");
    }

    /**
     * Parses a 6-column motor-protection status frame:
     * {@code STATUS,time_ms,motor_status,protection_state,pwm,latched}.
     */
    public MotorProtectionStatus parseStatusFrame(String rawLine) throws TelemetryParseException {
        if (rawLine == null || rawLine.isBlank()) {
            throw new TelemetryParseException("Status line must not be null or blank");
        }

        String sanitized = rawLine.endsWith("\r")
                ? rawLine.substring(0, rawLine.length() - 1)
                : rawLine;

        String[] tokens = sanitized.split(",", -1);
        if (tokens.length != STATUS_COLUMNS) {
            throw new TelemetryParseException(
                    "Expected " + STATUS_COLUMNS + " STATUS CSV columns but found " + tokens.length);
        }

        for (int i = 0; i < tokens.length; i++) {
            tokens[i] = tokens[i].trim();
            if (tokens[i].isEmpty()) {
                throw new TelemetryParseException("STATUS column at index " + i + " must not be empty");
            }
        }

        if (!"STATUS".equals(tokens[0])) {
            throw new TelemetryParseException("Expected STATUS prefix but found '" + tokens[0] + "'");
        }

        parseNonNegativeLong(tokens[1], "time_ms");
        MotorStatus motorStatus = MotorStatus.fromString(tokens[2])
                .orElseThrow(() -> new TelemetryParseException("Unknown motor_status: '" + tokens[2] + "'"));
        ProtectionState protectionState = ProtectionState.fromString(tokens[3])
                .orElseThrow(() -> new TelemetryParseException("Unknown protection_state: '" + tokens[3] + "'"));
        int pwm = parsePwm(tokens[4]);
        boolean latched = parseLatched(tokens[5]);

        return new MotorProtectionStatus(motorStatus, protectionState, pwm, latched);
    }

    private static int parsePwm(String token) throws TelemetryParseException {
        int pwm = parseInt(token, "pwm");
        if (pwm < 0 || pwm > 255) {
            throw new TelemetryParseException("pwm must be between 0 and 255: " + pwm);
        }
        return pwm;
    }

    private static boolean parseLatched(String token) throws TelemetryParseException {
        String normalized = token.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "1", "true" -> true;
            case "0", "false" -> false;
            default -> throw new TelemetryParseException("Invalid latched value: '" + token + "'");
        };
    }

    private static long parseNonNegativeLong(String token, String fieldName) throws TelemetryParseException {
        try {
            long value = Long.parseLong(token);
            if (value < 0) {
                throw new TelemetryParseException(fieldName + " must be non-negative: " + value);
            }
            return value;
        } catch (NumberFormatException e) {
            throw new TelemetryParseException("Invalid integer for " + fieldName + ": '" + token + "'", e);
        }
    }

    private static int parseInt(String token, String fieldName) throws TelemetryParseException {
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            throw new TelemetryParseException("Invalid integer for " + fieldName + ": '" + token + "'", e);
        }
    }

    private static double parseNonNegativeFiniteDouble(String token, String fieldName)
            throws TelemetryParseException {
        try {
            double value = Double.parseDouble(token);
            if (!Double.isFinite(value) || value < 0.0) {
                throw new TelemetryParseException(
                        fieldName + " must be finite and non-negative: '" + token + "'");
            }
            return value;
        } catch (NumberFormatException e) {
            throw new TelemetryParseException("Invalid number for " + fieldName + ": '" + token + "'", e);
        }
    }
}

