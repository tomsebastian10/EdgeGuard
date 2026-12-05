package com.edgeguard.rmi;

import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;

import java.rmi.Remote;
import java.rmi.RemoteException;
import java.util.List;
import java.util.Map;

/**
 * Remote Java RMI service contract for submitting EdgeGuard telemetry and querying
 * live analytics and historical SQLite records.
 */
public interface CollisionAlertService extends Remote {

    String DEFAULT_SERVICE_NAME = "EdgeGuardCollisionAlertService";

    /**
     * Processes an incoming telemetry packet, calculates its severity, persists it,
     * and returns the scored {@link ClassificationEvent}.
     */
    ClassificationEvent submitTelemetry(TelemetryPacket packet) throws RemoteException;

    /**
     * Updates the latest live motor-protection status without creating a sensor reading
     * or classification event.
     */
    void updateMotorStatus(MotorProtectionStatus status) throws RemoteException;

    /**
     * Registers the bridge's {@link MotorCommandTarget} callback for downlink motor commands.
     */
    void registerCommandTarget(MotorCommandTarget target) throws RemoteException;

    /**
     * Sends a motor command to the connected ESP32 via the registered {@link MotorCommandTarget}
     * and returns the sequence-correlated {@link CommandAck}.
     */
    CommandAck sendMotorCommand(MotorCommand.CommandType type, Integer pwm) throws RemoteException;

    /**
     * Returns an immutable live snapshot from the in-memory monitor.
     */
    DashboardSnapshot getLiveSnapshot(int recentLimit, int topEventsLimit) throws RemoteException;

    /**
     * Queries up to {@code limit} recent vibration readings from SQLite persistence.
     */
    List<VibrationReading> getHistoricalReadings(int limit) throws RemoteException;

    /**
     * Queries up to {@code limit} highest-severity classification events from SQLite persistence.
     */
    List<ClassificationEvent> getHistoricalTopSeverityEvents(int limit) throws RemoteException;

    /**
     * Queries persisted classification counts grouped by {@link VibrationClass}.
     */
    Map<VibrationClass, Long> getPersistedClassificationCounts() throws RemoteException;
}

