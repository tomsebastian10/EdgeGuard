package com.edgeguard.persistence;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.util.List;
import java.util.Map;

/**
 * Persistence contract for storing and querying EdgeGuard vibration readings and classification events.
 */
public interface TelemetryRepository {

    /**
     * Atomically persists a {@link TelemetryPacket}'s reading and scored classification event.
     *
     * @param packet telemetry packet whose event must already have a calculated severity score
     */
    void save(TelemetryPacket packet);

    /**
     * Returns up to {@code limit} most recent {@link VibrationReading}s ordered newest-first.
     */
    List<VibrationReading> findRecentReadings(int limit);

    /**
     * Returns up to {@code limit} {@link ClassificationEvent}s ordered highest-severity-first.
     */
    List<ClassificationEvent> findTopSeverityEvents(int limit);

    /**
     * Returns total persisted classification counts for all {@link VibrationClass} values.
     */
    Map<VibrationClass, Long> getClassificationCounts();
}

