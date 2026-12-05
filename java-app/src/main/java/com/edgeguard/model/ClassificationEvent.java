package com.edgeguard.model;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable TinyML classification event associated with a 32-sample inference window.
 * Severity is optional at ingestion time and assigned later by the analytics layer.
 */
public record ClassificationEvent(
        long timeMs,
        VibrationClass vibrationClass,
        Instant receivedAt,
        Double severityScore
) implements Serializable {
    private static final long serialVersionUID = 1L;
    public ClassificationEvent {
        if (timeMs < 0) {
            throw new IllegalArgumentException("timeMs must be non-negative: " + timeMs);
        }
        Objects.requireNonNull(vibrationClass, "vibrationClass must not be null");
        Objects.requireNonNull(receivedAt, "receivedAt must not be null");
        if (severityScore != null && (!Double.isFinite(severityScore) || severityScore < 0.0)) {
            throw new IllegalArgumentException("severityScore must be finite and non-negative: " + severityScore);
        }
    }

    /**
     * Creates a classification event before severity scoring has been performed.
     */
    public ClassificationEvent(long timeMs, VibrationClass vibrationClass, Instant receivedAt) {
        this(timeMs, vibrationClass, receivedAt, null);
    }

    /**
     * Returns a copy of this event with an assigned severity score.
     */
    public ClassificationEvent withSeverityScore(double severityScore) {
        return new ClassificationEvent(timeMs, vibrationClass, receivedAt, severityScore);
    }

    public boolean hasSeverityScore() {
        return severityScore != null;
    }
}

