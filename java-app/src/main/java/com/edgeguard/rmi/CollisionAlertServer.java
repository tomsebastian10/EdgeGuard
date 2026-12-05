package com.edgeguard.rmi;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.SeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.config.AppConfig;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.persistence.PersistenceException;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.persistence.TelemetryRepository;
import com.edgeguard.web.EdgeGuardHttpServer;
import com.edgeguard.web.WebConfig;

import java.io.IOException;
import java.rmi.NoSuchObjectException;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Java RMI server implementing {@link CollisionAlertService}.
 * Processes incoming telemetry through {@link TelemetryProcessingService} and exposes
 * live analytics and SQLite historical queries to remote clients such as {@code EdgeGuardDashboard}.
 */
public final class CollisionAlertServer implements CollisionAlertService, AutoCloseable {

    private static final long DEFAULT_COMMAND_TIMEOUT_MS = 1_500L;
    private static final Logger LOGGER = Logger.getLogger(CollisionAlertServer.class.getName());

    private final int rmiPort;
    private final String serviceName;
    private final TelemetryMonitor monitor;
    private final TelemetryRepository repository;
    private final TelemetryProcessingService processingService;
    private final WebConfig webConfig;
    private final Clock clock;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong commandSeq = new AtomicLong(1L);
    private volatile Registry registry;
    private volatile EdgeGuardHttpServer httpServer;
    private volatile MotorCommandTarget commandTarget;
    private volatile ClassificationEvent latestEvent;
    private volatile MotorProtectionStatus latestMotorStatus;
    private volatile Instant latestMotorStatusUpdatedAt;

    public CollisionAlertServer(
            int rmiPort,
            String serviceName,
            TelemetryMonitor monitor,
            TelemetryRepository repository,
            TelemetryProcessingService processingService) {
        this(rmiPort, serviceName, monitor, repository, processingService, null);
    }

    public CollisionAlertServer(
            int rmiPort,
            String serviceName,
            TelemetryMonitor monitor,
            TelemetryRepository repository,
            TelemetryProcessingService processingService,
            WebConfig webConfig) {
        this(rmiPort, serviceName, monitor, repository, processingService, webConfig, Clock.systemUTC());
    }

    public CollisionAlertServer(
            int rmiPort,
            String serviceName,
            TelemetryMonitor monitor,
            TelemetryRepository repository,
            TelemetryProcessingService processingService,
            WebConfig webConfig,
            Clock clock) {
        if (rmiPort < 1 || rmiPort > 65535) {
            throw new IllegalArgumentException("rmiPort must be between 1 and 65535: " + rmiPort);
        }
        Objects.requireNonNull(serviceName, "serviceName must not be null");
        if (serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank");
        }
        this.rmiPort = rmiPort;
        this.serviceName = serviceName.trim();
        this.monitor = Objects.requireNonNull(monitor, "monitor must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.processingService = Objects.requireNonNull(processingService, "processingService must not be null");
        this.webConfig = webConfig;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Starts the local RMI registry, exports this service, binds it under {@code serviceName},
     * and starts the REST HTTP server if {@link WebConfig} was provided.
     */
    public synchronized void start() throws RemoteException {
        if (running.get()) {
            throw new IllegalStateException("CollisionAlertServer is already running");
        }

        Registry createdRegistry = LocateRegistry.createRegistry(rmiPort);
        CollisionAlertService stub = (CollisionAlertService) UnicastRemoteObject.exportObject(this, 0);
        createdRegistry.rebind(serviceName, stub);

        EdgeGuardHttpServer startedHttp = null;
        if (webConfig != null) {
            startedHttp = new EdgeGuardHttpServer(webConfig, this);
            try {
                startedHttp.start();
            } catch (IOException e) {
                cleanupRmi(createdRegistry);
                throw new RemoteException("Failed to start EdgeGuardHttpServer", e);
            }
        }

        this.registry = createdRegistry;
        this.httpServer = startedHttp;
        this.running.set(true);
        LOGGER.log(Level.INFO, "CollisionAlertServer bound ''{0}'' on RMI port {1}",
                new Object[]{serviceName, String.valueOf(rmiPort)});
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getRmiPort() {
        return rmiPort;
    }

    public int getHttpPort() {
        EdgeGuardHttpServer http = this.httpServer;
        return http != null ? http.getLocalPort() : -1;
    }

    public String getServiceName() {
        return serviceName;
    }

    @Override
    public ClassificationEvent submitTelemetry(TelemetryPacket packet) throws RemoteException {
        if (packet == null) {
            throw new IllegalArgumentException("packet must not be null");
        }
        ClassificationEvent scored = processingService.processAndSave(packet);
        this.latestEvent = scored;
        if (packet.motorStatus() != null) {
            recordMotorStatus(packet.motorStatus());
        }
        return scored;
    }

    @Override
    public void updateMotorStatus(MotorProtectionStatus status) throws RemoteException {
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        recordMotorStatus(status);
    }

    @Override
    public void registerCommandTarget(MotorCommandTarget target) throws RemoteException {
        this.commandTarget = Objects.requireNonNull(target, "target must not be null");
    }

    @Override
    public CommandAck sendMotorCommand(MotorCommand.CommandType type, Integer pwm) throws RemoteException {
        if (type == null) {
            throw new IllegalArgumentException("type must not be null");
        }
        if (!running.get()) {
            throw new RemoteException("CollisionAlertServer is not running");
        }
        MotorCommandTarget target = this.commandTarget;
        if (target == null) {
            throw new RemoteException("No ESP32 command target registered");
        }
        MotorCommand command = new MotorCommand(commandSeq.getAndIncrement(), type, pwm);
        CommandAck ack = target.executeCommand(command, DEFAULT_COMMAND_TIMEOUT_MS);
        if (ack != null && ack.motorStatus() != null) {
            recordMotorStatus(ack.motorStatus());
        }
        return ack;
    }

    private void recordMotorStatus(MotorProtectionStatus status) {
        this.latestMotorStatus = status;
        this.latestMotorStatusUpdatedAt = Instant.now(clock);
    }

    @Override
    public DashboardSnapshot getLiveSnapshot(int recentLimit, int topEventsLimit) throws RemoteException {
        if (recentLimit <= 0) {
            throw new IllegalArgumentException("recentLimit must be positive: " + recentLimit);
        }
        if (topEventsLimit <= 0) {
            throw new IllegalArgumentException("topEventsLimit must be positive: " + topEventsLimit);
        }

        List<VibrationReading> allRecent = monitor.getRecentReadings();
        int fromIndex = Math.max(0, allRecent.size() - recentLimit);
        List<VibrationReading> recentSlice = List.copyOf(allRecent.subList(fromIndex, allRecent.size()));

        List<ClassificationEvent> allTop = monitor.getTopSeverityEvents();
        int toIndex = Math.min(allTop.size(), topEventsLimit);
        List<ClassificationEvent> topSlice = List.copyOf(allTop.subList(0, toIndex));

        return new DashboardSnapshot(
                recentSlice,
                topSlice,
                monitor.getClassificationCounts(),
                latestEvent,
                latestMotorStatus,
                latestMotorStatusUpdatedAt
        );
    }

    @Override
    public List<VibrationReading> getHistoricalReadings(int limit) throws RemoteException {
        return repository.findRecentReadings(limit);
    }

    @Override
    public List<ClassificationEvent> getHistoricalTopSeverityEvents(int limit) throws RemoteException {
        return repository.findTopSeverityEvents(limit);
    }

    @Override
    public Map<VibrationClass, Long> getPersistedClassificationCounts() throws RemoteException {
        return repository.getClassificationCounts();
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        this.commandTarget = null;

        EdgeGuardHttpServer http = this.httpServer;
        this.httpServer = null;
        if (http != null) {
            http.close();
        }

        Registry reg = this.registry;
        this.registry = null;
        cleanupRmi(reg);
        LOGGER.info("CollisionAlertServer stopped");
    }

    private void cleanupRmi(Registry reg) {
        if (reg != null) {
            try {
                reg.unbind(serviceName);
            } catch (RemoteException | NotBoundException ignored) {
                // Best-effort cleanup during shutdown.
            }
        }

        try {
            UnicastRemoteObject.unexportObject(this, true);
        } catch (NoSuchObjectException ignored) {
            // Already unexported.
        }

        if (reg != null) {
            try {
                UnicastRemoteObject.unexportObject(reg, true);
            } catch (NoSuchObjectException ignored) {
                // Already unexported.
            }
        }
    }

    public static void main(String[] args) {
        final RmiConfig rmiConfig;
        final WebConfig webConfig;
        final AppConfig appConfig;
        try {
            rmiConfig = RmiConfig.loadPermissive(args);
            webConfig = WebConfig.loadPermissive(args);
            appConfig = AppConfig.load(filterOutNonAppArgs(args));
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.SEVERE, "Invalid CollisionAlertServer configuration: {0}", e.getMessage());
            System.exit(1);
            return;
        }

        SqliteConnectionProvider connectionProvider = new SqliteConnectionProvider(appConfig.databasePath());
        try {
            connectionProvider.initializeSchema();
        } catch (PersistenceException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to initialize SQLite database at " + appConfig.databasePath(), e);
            System.exit(1);
            return;
        }

        SeverityCalculator severityCalculator = new DefaultSeverityCalculator();
        TelemetryMonitor monitor = new TelemetryMonitor(severityCalculator);
        TelemetryRepository repository = new SqliteTelemetryRepository(connectionProvider);
        TelemetryProcessingService processingService = new TelemetryProcessingService(monitor, repository);

        CollisionAlertServer server = new CollisionAlertServer(
                rmiConfig.port(), rmiConfig.serviceName(), monitor, repository, processingService, webConfig);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Thread shutdownHook = new Thread(() -> {
            LOGGER.info("Shutdown signal received; stopping CollisionAlertServer...");
            server.close();
            shutdownLatch.countDown();
        }, "edgeguard-rmi-server-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        try {
            server.start();
        } catch (RemoteException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to start CollisionAlertServer on RMI port " + rmiConfig.port(), e);
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // JVM is already shutting down.
            }
            server.close();
            System.exit(1);
            return;
        }

        LOGGER.log(Level.INFO,
                "CollisionAlertServer ready | rmiPort={0} | httpPort={1} | service={2} | db={3}",
                new Object[]{
                        String.valueOf(server.getRmiPort()),
                        String.valueOf(server.getHttpPort()),
                        server.getServiceName(),
                        appConfig.databasePath()
                });

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            server.close();
        }
    }

    static String[] filterOutRmiArgs(String[] args) {
        return filterOutNonAppArgs(args);
    }

    public static String[] filterOutNonAppArgs(String[] args) {
        List<String> remaining = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) {
                continue;
            }
            if (arg.startsWith("--rmi-host=") || arg.startsWith("--rmi-port=") || arg.startsWith("--rmi-service=")
                    || arg.startsWith("--http-bind=") || arg.startsWith("--http-port=") || arg.startsWith("--cors-origins=")) {
                continue;
            }
            if ("--rmi-host".equals(arg) || "--rmi-port".equals(arg) || "--rmi-service".equals(arg)
                    || "--http-bind".equals(arg) || "--http-port".equals(arg) || "--cors-origins".equals(arg)) {
                i++;
                continue;
            }
            remaining.add(arg);
        }
        return remaining.toArray(String[]::new);
    }
}

