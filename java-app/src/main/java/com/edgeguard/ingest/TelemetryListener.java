package com.edgeguard.ingest;

import com.edgeguard.model.TelemetryPacket;

/**
 * Callback interface invoked when a valid {@link TelemetryPacket} is received.
 */
@FunctionalInterface
public interface TelemetryListener {

    /**
     * Handles a decoded telemetry packet.
     *
     * @param packet validated telemetry packet
     */
    void onTelemetry(TelemetryPacket packet);
}

