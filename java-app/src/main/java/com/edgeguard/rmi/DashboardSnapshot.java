package com.edgeguard.rmi;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.io.Serializable;
import java.time.Instant;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, RMI-serializable snapshot of live telemetry state for dashboard rendering.
 */
public record DashboardSnapshot(
        List<VibrationReading> recentReadings,
        List<ClassificationEvent> topSeverityEvents,
        Map<VibrationClass, Long> classificationCounts,
        ClassificationEvent latestEvent,
        MotorProtectionStatus latestMotorStatus,
        Instant latestMotorStatusUpdatedAt
) implements Serializable {
    private static final long serialVersionUID = 1L;

    public DashboardSnapshot {
        Objects.requireNonNull(recentReadings, "recentReadings must not be null");
        Objects.requireNonNull(topSeverityEvents, "topSeverityEvents must not be null");
        Objects.requireNonNull(classificationCounts, "classificationCounts must not be null");

        recentReadings = List.copyOf(recentReadings);
        topSeverityEvents = List.copyOf(topSeverityEvents);

        EnumMap<VibrationClass, Long> copy = new EnumMap<>(VibrationClass.class);
        for (VibrationClass vc : VibrationClass.values()) {
            copy.put(vc, classificationCounts.getOrDefault(vc, 0L));
        }
        classificationCounts = Collections.unmodifiableMap(copy);
    }

    public DashboardSnapshot(
            List<VibrationReading> recentReadings,
            List<ClassificationEvent> topSeverityEvents,
            Map<VibrationClass, Long> classificationCounts,
            ClassificationEvent latestEvent) {
        this(recentReadings, topSeverityEvents, classificationCounts, latestEvent, null, null);
    }

    public DashboardSnapshot(
            List<VibrationReading> recentReadings,
            List<ClassificationEvent> topSeverityEvents,
            Map<VibrationClass, Long> classificationCounts,
            ClassificationEvent latestEvent,
            MotorProtectionStatus latestMotorStatus) {
        this(recentReadings, topSeverityEvents, classificationCounts, latestEvent, latestMotorStatus, null);
    }
}

