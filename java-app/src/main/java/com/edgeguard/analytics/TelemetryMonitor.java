package com.edgeguard.analytics;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;

/**
 * Thread-safe in-memory analytics coordinator for EdgeGuard telemetry.
 *
 * <p>Maintains:
 * <ul>
 *   <li>A bounded {@link ArrayDeque} of recent {@link VibrationReading} windows.</li>
 *   <li>A bounded {@link PriorityQueue} of the highest-severity {@link ClassificationEvent}s (highest first).</li>
 *   <li>An {@link EnumMap} tracking per-{@link VibrationClass} event counts.</li>
 * </ul>
 */
public final class TelemetryMonitor {

    public static final int DEFAULT_HISTORY_CAPACITY = 100;
    public static final int DEFAULT_TOP_EVENTS_CAPACITY = 100;

    private static final Comparator<ClassificationEvent> LOWEST_SEVERITY_FIRST =
            Comparator.comparingDouble((ClassificationEvent e) -> e.severityScore() != null ? e.severityScore() : 0.0)
                    .thenComparingLong(ClassificationEvent::timeMs)
                    .thenComparing(ClassificationEvent::receivedAt);

    private static final Comparator<ClassificationEvent> HIGHEST_SEVERITY_FIRST =
            LOWEST_SEVERITY_FIRST.reversed();

    private final SeverityCalculator severityCalculator;
    private final int historyCapacity;
    private final int topEventsCapacity;

    private final Object lock = new Object();
    private final ArrayDeque<VibrationReading> recentReadings;
    private final PriorityQueue<ClassificationEvent> topSeverityEvents;
    private final EnumMap<VibrationClass, Long> classificationCounts;

    public TelemetryMonitor(SeverityCalculator severityCalculator) {
        this(severityCalculator, DEFAULT_HISTORY_CAPACITY, DEFAULT_TOP_EVENTS_CAPACITY);
    }

    public TelemetryMonitor(SeverityCalculator severityCalculator, int historyCapacity, int topEventsCapacity) {
        this.severityCalculator = Objects.requireNonNull(severityCalculator, "severityCalculator must not be null");
        if (historyCapacity <= 0) {
            throw new IllegalArgumentException("historyCapacity must be positive: " + historyCapacity);
        }
        if (topEventsCapacity <= 0) {
            throw new IllegalArgumentException("topEventsCapacity must be positive: " + topEventsCapacity);
        }
        this.historyCapacity = historyCapacity;
        this.topEventsCapacity = topEventsCapacity;
        this.recentReadings = new ArrayDeque<>(historyCapacity);
        this.topSeverityEvents = new PriorityQueue<>(topEventsCapacity, HIGHEST_SEVERITY_FIRST);
        this.classificationCounts = new EnumMap<>(VibrationClass.class);
        for (VibrationClass vibrationClass : VibrationClass.values()) {
            this.classificationCounts.put(vibrationClass, 0L);
        }
    }

    /**
     * Scores the incoming {@link TelemetryPacket} and updates recent history, top-severity events,
     * and classification counts atomically.
     *
     * @return the scored immutable {@link ClassificationEvent}
     */
    public ClassificationEvent process(TelemetryPacket packet) {
        Objects.requireNonNull(packet, "packet must not be null");

        VibrationReading reading = packet.reading();
        ClassificationEvent rawEvent = packet.event();

        double severity = severityCalculator.calculateSeverity(
                rawEvent.vibrationClass(),
                reading.accStd(),
                reading.gyroStd());
        if (!Double.isFinite(severity) || severity < 0.0) {
            throw new IllegalStateException("Calculated severity must be finite and non-negative: " + severity);
        }

        ClassificationEvent scoredEvent = rawEvent.withSeverityScore(severity);

        synchronized (lock) {
            if (recentReadings.size() == historyCapacity) {
                recentReadings.pollFirst();
            }
            recentReadings.offerLast(reading);

            if (topSeverityEvents.size() < topEventsCapacity) {
                topSeverityEvents.offer(scoredEvent);
            } else {
                ClassificationEvent lowest = Collections.min(topSeverityEvents, LOWEST_SEVERITY_FIRST);
                if (LOWEST_SEVERITY_FIRST.compare(scoredEvent, lowest) > 0) {
                    topSeverityEvents.remove(lowest);
                    topSeverityEvents.offer(scoredEvent);
                }
            }

            classificationCounts.merge(scoredEvent.vibrationClass(), 1L, Long::sum);
        }

        return scoredEvent;
    }

    /**
     * Returns an immutable snapshot of recent vibration readings ordered oldest-to-newest.
     */
    public List<VibrationReading> getRecentReadings() {
        synchronized (lock) {
            return List.copyOf(recentReadings);
        }
    }

    /**
     * Returns an immutable snapshot of the retained top-severity events ordered highest-severity-first.
     */
    public List<ClassificationEvent> getTopSeverityEvents() {
        synchronized (lock) {
            List<ClassificationEvent> ordered = new ArrayList<>(topSeverityEvents);
            ordered.sort(HIGHEST_SEVERITY_FIRST);
            return List.copyOf(ordered);
        }
    }

    /**
     * Returns the highest-severity event currently retained, if any.
     */
    public Optional<ClassificationEvent> peekHighestSeverityEvent() {
        synchronized (lock) {
            return Optional.ofNullable(topSeverityEvents.peek());
        }
    }

    /**
     * Returns an immutable snapshot of classification counts for all {@link VibrationClass} values.
     */
    public Map<VibrationClass, Long> getClassificationCounts() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new EnumMap<>(classificationCounts));
        }
    }
}

