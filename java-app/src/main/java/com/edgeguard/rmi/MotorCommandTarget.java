package com.edgeguard.rmi;

import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;

import java.rmi.Remote;
import java.rmi.RemoteException;

/**
 * Remote callback implemented by {@link Esp32RmiBridge} so {@link CollisionAlertServer}
 * can forward motor commands to the connected ESP32 over TCP.
 */
public interface MotorCommandTarget extends Remote {

    /**
     * Sends a {@link MotorCommand} to the connected ESP32 and waits up to {@code timeoutMs}
     * for the matching {@link CommandAck}.
     */
    CommandAck executeCommand(MotorCommand command, long timeoutMs) throws RemoteException;
}
