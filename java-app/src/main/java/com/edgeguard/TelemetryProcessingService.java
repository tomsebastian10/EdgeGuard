package com.edgeguard;

import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.ingest.TelemetryListener;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.persistence.PersistenceException;
import com.edgeguard.persistence.TelemetryRepository;

import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Coordinates telemetry processing between TCP ingestion, in-memory analytics,
 * and SQLite persistence.
 */
public final class TelemetryProcessingService implements TelemetryListener {

    private static final Logger LOGGER = Logger.getLogger(TelemetryProcessingService.class.getName());

    private final TelemetryMonitor monitor;
    private final TelemetryRepository repository;

    public TelemetryProcessingService(TelemetryMonitor monitor, TelemetryRepository repository) {
        this.monitor = Objects.requireNonNull(monitor, "monitor must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    @Override
    public void onTelemetry(TelemetryPacket packet) {
        processAndSave(packet);
    }

    /**
     * Scores the telemetry packet via {@link TelemetryMonitor}, persists it through
     * {@link TelemetryRepository} (isolating persistence errors), and returns the scored event.
     */
    public ClassificationEvent processAndSave(TelemetryPacket packet) {
        Objects.requireNonNull(packet, "packet must not be null");

        ClassificationEvent scoredEvent = monitor.process(packet);
        TelemetryPacket scoredPacket = new TelemetryPacket(packet.reading(), scoredEvent);

        try {
            repository.save(scoredPacket);
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to persist telemetry packet at time_ms=" + scoredPacket.reading().timeMs(), e);
        }
        return scoredEvent;
    }
}
