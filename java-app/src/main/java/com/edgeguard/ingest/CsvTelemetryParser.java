package com.edgeguard.ingest;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Parses newline-delimited ESP32 TinyML CSV frames of the form:
 * {@code time_ms,pred_id,label,acc_std,gyro_std}.
 *
 * <p>Parsing intentionally leaves {@link ClassificationEvent#severityScore()} unassigned
 * so severity scoring remains decoupled in the analytics layer.
 */
public final class CsvTelemetryParser implements TelemetryParser {

    private static final int EXPECTED_COLUMNS = 5;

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
        if (tokens.length != EXPECTED_COLUMNS) {
            throw new TelemetryParseException(
                    "Expected " + EXPECTED_COLUMNS + " CSV columns but found " + tokens.length);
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
        return new TelemetryPacket(reading, event);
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

