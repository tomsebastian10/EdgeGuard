package com.edgeguard;

import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.config.AppConfig;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.persistence.PersistenceException;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.persistence.TelemetryRepository;
import com.edgeguard.rmi.CollisionAlertServer;
import com.edgeguard.rmi.Esp32RmiBridge;
import com.edgeguard.web.WebConfig;

import java.io.IOException;
import java.rmi.RemoteException;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Combined backend launcher for containerized and headless deployments.
 * Starts {@link CollisionAlertServer} (RMI + REST HTTP) and {@link Esp32RmiBridge} (TCP)
 * in one JVM without launching the Swing desktop UI.
 */
public final class EdgeGuardBackendLauncher {

    private static final Logger LOGGER = Logger.getLogger(EdgeGuardBackendLauncher.class.getName());

    private EdgeGuardBackendLauncher() {
    }

    /**
     * Running backend handle owning both {@link CollisionAlertServer} and {@link Esp32RmiBridge}.
     */
    public static final class RunningBackend implements AutoCloseable {
        private final CollisionAlertServer server;
        private final Esp32RmiBridge bridge;

        private RunningBackend(CollisionAlertServer server, Esp32RmiBridge bridge) {
            this.server = server;
            this.bridge = bridge;
        }

        public CollisionAlertServer server() {
            return server;
        }

        public Esp32RmiBridge bridge() {
            return bridge;
        }

        @Override
        public void close() {
            bridge.close();
            server.close();
        }
    }

    /**
     * Initializes SQLite schema and starts {@link CollisionAlertServer} and {@link Esp32RmiBridge}.
     */
    public static RunningBackend start(AppConfig appConfig, RmiConfig rmiConfig, WebConfig webConfig)
            throws IOException {
        Objects.requireNonNull(appConfig, "appConfig must not be null");
        Objects.requireNonNull(rmiConfig, "rmiConfig must not be null");
        Objects.requireNonNull(webConfig, "webConfig must not be null");

        if (System.getProperty("java.rmi.server.hostname") == null) {
            System.setProperty("java.rmi.server.hostname", rmiConfig.host());
        }

        SqliteConnectionProvider connectionProvider = new SqliteConnectionProvider(appConfig.databasePath());
        connectionProvider.initializeSchema();

        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator());
        TelemetryRepository repository = new SqliteTelemetryRepository(connectionProvider);
        TelemetryProcessingService processingService = new TelemetryProcessingService(monitor, repository);

        CollisionAlertServer server = new CollisionAlertServer(
                rmiConfig.port(), rmiConfig.serviceName(), monitor, repository, processingService, webConfig);
        Esp32RmiBridge bridge = new Esp32RmiBridge(
                appConfig.bindAddress(), appConfig.port(), rmiConfig);

        try {
            server.start();
            bridge.start();
            return new RunningBackend(server, bridge);
        } catch (IOException | RuntimeException e) {
            bridge.close();
            server.close();
            throw e;
        }
    }

    public static void main(String[] args) {
        final AppConfig appConfig;
        final RmiConfig rmiConfig;
        final WebConfig webConfig;
        try {
            rmiConfig = RmiConfig.loadPermissive(args);
            webConfig = WebConfig.loadPermissive(args);
            appConfig = AppConfig.load(CollisionAlertServer.filterOutNonAppArgs(args));
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.SEVERE, "Invalid EdgeGuardBackendLauncher configuration: {0}", e.getMessage());
            System.exit(1);
            return;
        }

        final RunningBackend backend;
        try {
            backend = start(appConfig, rmiConfig, webConfig);
        } catch (PersistenceException | IOException e) {
            LOGGER.log(Level.SEVERE, "Failed to start EdgeGuard backend", e);
            System.exit(1);
            return;
        }

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOGGER.info("Shutdown signal received; stopping EdgeGuard backend...");
            backend.close();
            shutdownLatch.countDown();
        }, "edgeguard-backend-shutdown"));

        LOGGER.log(Level.INFO,
                "EdgeGuard backend ready | tcp={0}:{1} | http={2}:{3} | rmi={4}:{5}/{6} | db={7}",
                new Object[]{
                        appConfig.bindAddress(),
                        String.valueOf(backend.bridge().getTcpPort()),
                        webConfig.bindAddress(),
                        String.valueOf(backend.server().getHttpPort()),
                        rmiConfig.host(),
                        String.valueOf(backend.server().getRmiPort()),
                        backend.server().getServiceName(),
                        appConfig.databasePath()
                });

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            backend.close();
        }
    }
}

