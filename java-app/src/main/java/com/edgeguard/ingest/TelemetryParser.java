package com.edgeguard.ingest;

import com.edgeguard.model.TelemetryPacket;

/**
 * Contract for decoding raw telemetry frames into validated {@link TelemetryPacket} instances.
 */
public interface TelemetryParser {

    /**
     * Parses a single telemetry frame.
     *
     * @param rawLine raw frame text received from the edge node
     * @return parsed and validated telemetry packet
     * @throws TelemetryParseException if the frame is malformed or fails validation
     */
    TelemetryPacket parse(String rawLine) throws TelemetryParseException;
}

