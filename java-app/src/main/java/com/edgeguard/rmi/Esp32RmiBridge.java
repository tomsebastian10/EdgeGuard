package com.edgeguard.rmi;

import com.edgeguard.config.AppConfig;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.ingest.CsvTelemetryParser;
import com.edgeguard.ingest.TcpTelemetryServer;
import com.edgeguard.ingest.TelemetryListener;
import com.edgeguard.ingest.TelemetryParser;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;

import java.io.IOException;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bridges ESP32 TCP telemetry frames to {@link CollisionAlertService} over Java RMI.
 * Reuses {@link TcpTelemetryServer} and {@link CsvTelemetryParser} and automatically
 * attempts RMI stub re-lookup on {@link RemoteException}.
 */
public final class Esp32RmiBridge implements TelemetryListener, AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(Esp32RmiBridge.class.getName());

    private final RmiConfig rmiConfig;
    private final TcpTelemetryServer tcpServer;
    private final Object rmiLock = new Object();

    private volatile CollisionAlertService remoteService;

    public Esp32RmiBridge(String bindAddress, int tcpPort, RmiConfig rmiConfig) {
        this(bindAddress, tcpPort, new CsvTelemetryParser(), rmiConfig);
    }

    public Esp32RmiBridge(String bindAddress, int tcpPort, TelemetryParser parser, RmiConfig rmiConfig) {
        this.rmiConfig = Objects.requireNonNull(rmiConfig, "rmiConfig must not be null");
        Objects.requireNonNull(parser, "parser must not be null");
        this.tcpServer = new TcpTelemetryServer(bindAddress, tcpPort, parser, this, this::onMotorStatus);
    }

    /**
     * Starts the underlying {@link TcpTelemetryServer} and performs an initial best-effort
     * RMI registry lookup.
     */
    public void start() throws IOException {
        try {
            refreshRemoteService();
        } catch (RemoteException | NotBoundException e) {
            LOGGER.log(Level.WARNING,
                    "Initial RMI lookup failed for {0}:{1}/{2}; will retry on incoming telemetry: {3}",
                    new Object[]{rmiConfig.host(), String.valueOf(rmiConfig.port()), rmiConfig.serviceName(), e.getMessage()});
        }
        tcpServer.start();
    }

    public int getTcpPort() {
        return tcpServer.getLocalPort();
    }

    public boolean isRunning() {
        return tcpServer.isRunning();
    }

    @Override
    public void onTelemetry(TelemetryPacket packet) {
        Objects.requireNonNull(packet, "packet must not be null");
        invokeWithRmiRetry(
                service -> service.submitTelemetry(packet),
                "telemetry packet time_ms=" + packet.reading().timeMs()
                        + " class=" + packet.event().vibrationClass());
    }

    public void onMotorStatus(MotorProtectionStatus status) {
        Objects.requireNonNull(status, "status must not be null");
        invokeWithRmiRetry(
                service -> service.updateMotorStatus(status),
                "motor status state=" + status.protectionState() + " pwm=" + status.pwm());
    }

    @FunctionalInterface
    private interface RmiCall {
        void call(CollisionAlertService service) throws RemoteException;
    }

    private void invokeWithRmiRetry(RmiCall rmiCall, String description) {
        try {
            CollisionAlertService service = getOrLookupService();
            rmiCall.call(service);
            return;
        } catch (RemoteException | NotBoundException firstFailure) {
            LOGGER.log(Level.WARNING,
                    "RMI forwarding failed for " + description + "; attempting RMI re-lookup and retry",
                    firstFailure);
            invalidateStub();
        }

        try {
            CollisionAlertService refreshed = refreshRemoteService();
            rmiCall.call(refreshed);
        } catch (RemoteException | NotBoundException retryFailure) {
            LOGGER.log(Level.SEVERE,
                    "Failed to forward " + description + " after RMI re-lookup",
                    retryFailure);
        }
    }

    private CollisionAlertService getOrLookupService() throws RemoteException, NotBoundException {
        CollisionAlertService current = this.remoteService;
        if (current != null) {
            return current;
        }
        return refreshRemoteService();
    }

    private CollisionAlertService refreshRemoteService() throws RemoteException, NotBoundException {
        synchronized (rmiLock) {
            Registry registry = LocateRegistry.getRegistry(rmiConfig.host(), rmiConfig.port());
            CollisionAlertService lookedUp = (CollisionAlertService) registry.lookup(rmiConfig.serviceName());
            this.remoteService = lookedUp;
            return lookedUp;
        }
    }

    private void invalidateStub() {
        synchronized (rmiLock) {
            this.remoteService = null;
        }
    }

    @Override
    public void close() {
        tcpServer.close();
        invalidateStub();
        LOGGER.info("Esp32RmiBridge stopped");
    }

    public static void main(String[] args) {
        final RmiConfig rmiConfig;
        final AppConfig appConfig;
        try {
            rmiConfig = RmiConfig.loadPermissive(args);
            appConfig = AppConfig.load(CollisionAlertServer.filterOutRmiArgs(args));
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.SEVERE, "Invalid Esp32RmiBridge configuration: {0}", e.getMessage());
            System.exit(1);
            return;
        }

        Esp32RmiBridge bridge = new Esp32RmiBridge(
                appConfig.bindAddress(), appConfig.port(), rmiConfig);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Thread shutdownHook = new Thread(() -> {
            LOGGER.info("Shutdown signal received; stopping Esp32RmiBridge...");
            bridge.close();
            shutdownLatch.countDown();
        }, "edgeguard-rmi-bridge-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        try {
            bridge.start();
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to start Esp32RmiBridge TCP server on " + appConfig.bindAddress() + ":" + appConfig.port(), e);
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down.
            }
            bridge.close();
            System.exit(1);
            return;
        }

        LOGGER.log(Level.INFO,
                "Esp32RmiBridge ready | tcp={0}:{1} | rmi={2}:{3}/{4}",
                new Object[]{
                        appConfig.bindAddress(),
                        String.valueOf(bridge.getTcpPort()),
                        rmiConfig.host(),
                        String.valueOf(rmiConfig.port()),
                        rmiConfig.serviceName()
                });

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            bridge.close();
        }
    }
}

