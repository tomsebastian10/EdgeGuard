package com.edgeguard.rmi;

import com.edgeguard.config.AppConfig;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.ingest.CsvTelemetryParser;
import com.edgeguard.ingest.TcpTelemetryServer;
import com.edgeguard.ingest.TelemetryListener;
import com.edgeguard.ingest.TelemetryParser;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;

import java.io.IOException;
import java.rmi.NoSuchObjectException;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bridges ESP32 TCP telemetry frames to {@link CollisionAlertService} over Java RMI,
 * and forwards downlink {@link MotorCommand}s back to the connected ESP32 over TCP.
 * Reuses {@link TcpTelemetryServer} and {@link CsvTelemetryParser} and automatically
 * attempts RMI stub re-lookup on {@link RemoteException}.
 */
public final class Esp32RmiBridge implements TelemetryListener, MotorCommandTarget, AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(Esp32RmiBridge.class.getName());
    private static final long INITIAL_RETRY_DELAY_MS = 250L;
    private static final long MAX_RETRY_DELAY_MS = 2_000L;
    private static final long DEFAULT_HEALTH_CHECK_INTERVAL_MS = 1_000L;

    private final RmiConfig rmiConfig;
    private final TcpTelemetryServer tcpServer;
    private final long healthCheckIntervalMs;
    private final Object rmiLock = new Object();
    private final Object schedulerLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile CollisionAlertService remoteService;
    private volatile MotorCommandTarget exportedCommandStub;
    private volatile ScheduledExecutorService registrationScheduler;
    private volatile long lastVerifiedNanos;
    private long currentRetryDelayMs = INITIAL_RETRY_DELAY_MS;

    public Esp32RmiBridge(String bindAddress, int tcpPort, RmiConfig rmiConfig) {
        this(bindAddress, tcpPort, new CsvTelemetryParser(), rmiConfig);
    }

    public Esp32RmiBridge(String bindAddress, int tcpPort, TelemetryParser parser, RmiConfig rmiConfig) {
        this(bindAddress, tcpPort, parser, rmiConfig, DEFAULT_HEALTH_CHECK_INTERVAL_MS);
    }

    Esp32RmiBridge(
            String bindAddress,
            int tcpPort,
            TelemetryParser parser,
            RmiConfig rmiConfig,
            long healthCheckIntervalMs) {
        this.rmiConfig = Objects.requireNonNull(rmiConfig, "rmiConfig must not be null");
        Objects.requireNonNull(parser, "parser must not be null");
        if (healthCheckIntervalMs <= 0) {
            throw new IllegalArgumentException("healthCheckIntervalMs must be positive: " + healthCheckIntervalMs);
        }
        this.healthCheckIntervalMs = healthCheckIntervalMs;
        this.tcpServer = new TcpTelemetryServer(bindAddress, tcpPort, parser, this, this::onMotorStatus);
    }

    /**
     * Starts the underlying {@link TcpTelemetryServer} and performs an initial best-effort
     * RMI registry lookup.
     */
    public synchronized void start() throws IOException {
        if (this.exportedCommandStub == null) {
            this.exportedCommandStub = (MotorCommandTarget) UnicastRemoteObject.exportObject(this, 0);
        }
        try {
            refreshRemoteService();
        } catch (RemoteException | NotBoundException e) {
            LOGGER.log(Level.WARNING,
                    "Initial RMI lookup failed for {0}:{1}/{2}; will retry automatically and on incoming telemetry: {3}",
                    new Object[]{rmiConfig.host(), String.valueOf(rmiConfig.port()), rmiConfig.serviceName(), e.getMessage()});
        }
        tcpServer.start();
        running.set(true);
        startRegistrationScheduler();
    }

    private void startRegistrationScheduler() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "edgeguard-rmi-registration");
            thread.setDaemon(true);
            return thread;
        });
        synchronized (schedulerLock) {
            this.registrationScheduler = scheduler;
            this.currentRetryDelayMs = INITIAL_RETRY_DELAY_MS;
        }
        long initialDelay = this.remoteService == null ? INITIAL_RETRY_DELAY_MS : healthCheckIntervalMs;
        scheduleNextRegistrationCheck(initialDelay);
    }

    private void scheduleNextRegistrationCheck(long delayMs) {
        synchronized (schedulerLock) {
            ScheduledExecutorService scheduler = this.registrationScheduler;
            if (!running.get() || scheduler == null || scheduler.isShutdown()) {
                return;
            }
            try {
                scheduler.schedule(this::runRegistrationCheck, delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
                // Scheduler is shutting down during close().
            }
        }
    }

    private void runRegistrationCheck() {
        if (!running.get()) {
            return;
        }
        boolean healthy = verifyOrRecoverRegistration();
        long nextDelayMs;
        synchronized (schedulerLock) {
            if (healthy) {
                this.currentRetryDelayMs = INITIAL_RETRY_DELAY_MS;
                nextDelayMs = healthCheckIntervalMs;
            } else {
                nextDelayMs = this.currentRetryDelayMs;
                this.currentRetryDelayMs = Math.min(this.currentRetryDelayMs * 2L, MAX_RETRY_DELAY_MS);
            }
        }
        scheduleNextRegistrationCheck(nextDelayMs);
    }

    private boolean verifyOrRecoverRegistration() {
        CollisionAlertService current = this.remoteService;
        if (current == null) {
            return tryRefreshRegistration("RMI registration recovered");
        }

        long elapsedNanos = System.nanoTime() - this.lastVerifiedNanos;
        if (elapsedNanos < TimeUnit.MILLISECONDS.toNanos(healthCheckIntervalMs)) {
            return true;
        }

        try {
            MotorCommandTarget stub = this.exportedCommandStub;
            if (stub != null) {
                current.registerCommandTarget(stub);
            } else {
                current.getLiveSnapshot(1, 1);
            }
            this.lastVerifiedNanos = System.nanoTime();
            return true;
        } catch (RemoteException staleFailure) {
            LOGGER.log(Level.WARNING,
                    "Cached RMI service for {0}:{1}/{2} is unreachable; attempting re-lookup",
                    new Object[]{rmiConfig.host(), String.valueOf(rmiConfig.port()), rmiConfig.serviceName()});
            invalidateStubIfSame(current);
            return tryRefreshRegistration("RMI registration recovered after server restart");
        }
    }

    private boolean tryRefreshRegistration(String successMessage) {
        try {
            refreshRemoteService();
            LOGGER.log(Level.INFO, "{0} for {1}:{2}/{3}",
                    new Object[]{successMessage, rmiConfig.host(), String.valueOf(rmiConfig.port()), rmiConfig.serviceName()});
            return true;
        } catch (RemoteException | NotBoundException ignored) {
            return false;
        }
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
        CollisionAlertService service = null;
        try {
            service = getOrLookupService();
            rmiCall.call(service);
            this.lastVerifiedNanos = System.nanoTime();
            return;
        } catch (RemoteException | NotBoundException firstFailure) {
            LOGGER.log(Level.WARNING,
                    "RMI forwarding failed for " + description + "; attempting RMI re-lookup and retry",
                    firstFailure);
            invalidateStubIfSame(service);
        }

        try {
            CollisionAlertService refreshed = refreshRemoteService();
            rmiCall.call(refreshed);
            this.lastVerifiedNanos = System.nanoTime();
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
        synchronized (rmiLock) {
            current = this.remoteService;
            if (current != null) {
                return current;
            }
            return refreshRemoteService();
        }
    }

    @Override
    public CommandAck executeCommand(MotorCommand command, long timeoutMs) throws RemoteException {
        Objects.requireNonNull(command, "command must not be null");
        try {
            return tcpServer.sendCommand(command, Duration.ofMillis(timeoutMs));
        } catch (TimeoutException e) {
            throw new RemoteException("Timed out waiting for ESP32 ACK for seq=" + command.seq(), e);
        } catch (IOException e) {
            throw new RemoteException("Failed to deliver command seq=" + command.seq() + " to ESP32", e);
        }
    }

    private CollisionAlertService refreshRemoteService() throws RemoteException, NotBoundException {
        synchronized (rmiLock) {
            Registry registry = LocateRegistry.getRegistry(rmiConfig.host(), rmiConfig.port());
            CollisionAlertService lookedUp = (CollisionAlertService) registry.lookup(rmiConfig.serviceName());
            MotorCommandTarget stub = this.exportedCommandStub;
            if (stub != null) {
                lookedUp.registerCommandTarget(stub);
            }
            this.remoteService = lookedUp;
            this.lastVerifiedNanos = System.nanoTime();
            return lookedUp;
        }
    }

    private void invalidateStubIfSame(CollisionAlertService expected) {
        synchronized (rmiLock) {
            if (expected == null || this.remoteService == expected) {
                this.remoteService = null;
            }
        }
    }

    private void invalidateStub() {
        synchronized (rmiLock) {
            this.remoteService = null;
        }
    }

    @Override
    public synchronized void close() {
        running.set(false);
        ScheduledExecutorService scheduler;
        synchronized (schedulerLock) {
            scheduler = this.registrationScheduler;
            this.registrationScheduler = null;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            try {
                scheduler.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        tcpServer.close();
        invalidateStub();
        if (this.exportedCommandStub != null) {
            try {
                UnicastRemoteObject.unexportObject(this, true);
            } catch (NoSuchObjectException ignored) {
                // Already unexported.
            }
            this.exportedCommandStub = null;
        }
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

