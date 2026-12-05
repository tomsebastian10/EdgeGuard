package com.edgeguard.model;

import java.util.Locale;
import java.util.Optional;

/**
 * TinyML vibration classification classes emitted by the EdgeGuard ESP32 node.
 */
public enum VibrationClass {
    BASELINE(0, "baseline"),
    NORMAL(1, "normal"),
    ABNORMAL(2, "abnormal");

    private final int id;
    private final String label;

    VibrationClass(int id, String label) {
        this.id = id;
        this.label = label;
    }

    public int id() {
        return id;
    }

    public String label() {
        return label;
    }

    /**
     * Resolves a {@link VibrationClass} from its numeric TinyML class ID.
     */
    public static Optional<VibrationClass> fromId(int id) {
        for (VibrationClass value : values()) {
            if (value.id == id) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves a {@link VibrationClass} from its case-insensitive string label.
     */
    public static Optional<VibrationClass> fromLabel(String label) {
        if (label == null) {
            return Optional.empty();
        }
        String normalized = label.trim().toLowerCase(Locale.ROOT);
        for (VibrationClass value : values()) {
            if (value.label.equals(normalized)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}

