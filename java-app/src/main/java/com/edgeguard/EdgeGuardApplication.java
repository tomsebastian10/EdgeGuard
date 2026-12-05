package com.edgeguard;

import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.SeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.config.AppConfig;
import com.edgeguard.ingest.CsvTelemetryParser;
import com.edgeguard.ingest.TcpTelemetryServer;
import com.edgeguard.ingest.TelemetryParser;
import com.edgeguard.persistence.PersistenceException;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.persistence.TelemetryRepository;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Application entry point for the EdgeGuard telemetry server.
 */
public final class EdgeGuardApplication {

    private static final Logger LOGGER = Logger.getLogger(EdgeGuardApplication.class.getName());

    private EdgeGuardApplication() {
    }

    public static void main(String[] args) {
        final AppConfig config;
        try {
            config = AppConfig.load(args);
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.SEVERE, "Invalid EdgeGuard configuration: {0}", e.getMessage());
            System.exit(1);
            return;
        }

        SqliteConnectionProvider connectionProvider = new SqliteConnectionProvider(config.databasePath());
        try {
            connectionProvider.initializeSchema();
        } catch (PersistenceException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to initialize SQLite database at " + config.databasePath(), e);
            System.exit(1);
            return;
        }

        TelemetryParser parser = new CsvTelemetryParser();
        SeverityCalculator severityCalculator = new DefaultSeverityCalculator();
        TelemetryMonitor monitor = new TelemetryMonitor(severityCalculator);
        TelemetryRepository repository = new SqliteTelemetryRepository(connectionProvider);
        TelemetryProcessingService processingService = new TelemetryProcessingService(monitor, repository);

        TcpTelemetryServer server = new TcpTelemetryServer(
                config.bindAddress(), config.port(), parser, processingService);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Thread shutdownHook = new Thread(() -> {
            LOGGER.info("Shutdown signal received; stopping EdgeGuard TCP server...");
            server.close();
            shutdownLatch.countDown();
        }, "edgeguard-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);

        try {
            server.start();
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE,
                    "Failed to start TCP server on " + config.bindAddress() + ":" + config.port(), e);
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
                "EdgeGuard started | bind={0} | port={1} | db={2}",
                new Object[]{config.bindAddress(), String.valueOf(server.getLocalPort()), config.databasePath()});

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.info("Main thread interrupted; shutting down EdgeGuard.");
            server.close();
        }
    }
}

