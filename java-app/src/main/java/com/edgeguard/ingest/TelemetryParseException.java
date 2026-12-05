package com.edgeguard.ingest;

/**
 * Thrown when an incoming telemetry frame cannot be parsed or fails validation rules.
 */
public class TelemetryParseException extends Exception {

    public TelemetryParseException(String message) {
        super(message);
    }

    public TelemetryParseException(String message, Throwable cause) {
        super(message, cause);
    }
}

