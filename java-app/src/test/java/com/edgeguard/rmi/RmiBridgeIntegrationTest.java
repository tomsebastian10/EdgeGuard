package com.edgeguard.rmi;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RmiBridgeIntegrationTest {

    @TempDir
    Path tempDir;

    private SqliteConnectionProvider connectionProvider;
    private SqliteTelemetryRepository repository;
    private TelemetryMonitor monitor;
    private TelemetryProcessingService processingService;
    private int rmiPort;
    private String serviceName;

    @BeforeEach
    void setUp() throws IOException {
        connectionProvider = new SqliteConnectionProvider(tempDir.resolve("rmi-test.db"));
        connectionProvider.initializeSchema();
        repository = new SqliteTelemetryRepository(connectionProvider);
        monitor = new TelemetryMonitor(new DefaultSeverityCalculator());
        processingService = new TelemetryProcessingService(monitor, repository);
        rmiPort = findAvailablePort();
        serviceName = "EdgeGuardTestService-" + rmiPort;
    }

    @Test
    void forwardsTcpTelemetryOverRmiAndPersistsToSqlite() throws Exception {
        RmiConfig rmiConfig = new RmiConfig("127.0.0.1", rmiPort, serviceName);

        try (CollisionAlertServer server = new CollisionAlertServer(
                rmiPort, serviceName, monitor, repository, processingService);
             Esp32RmiBridge bridge = new Esp32RmiBridge("127.0.0.1", 0, rmiConfig)) {

            server.start();
            bridge.start();
            assertTrue(server.isRunning());
            assertTrue(bridge.isRunning());
            assertTrue(bridge.getTcpPort() > 0);

            sendCsvLines(bridge.getTcpPort(),
                    "1000,2,abnormal,0.14,10.5",
                    "2000,1,normal,0.05,1.2",
                    "3000,0,baseline,0.01,0.1"
            );

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 3L, Duration.ofSeconds(5));

            Registry registry = LocateRegistry.getRegistry("127.0.0.1", rmiPort);
            CollisionAlertService remoteClient = (CollisionAlertService) registry.lookup(serviceName);

            DashboardSnapshot snapshot = remoteClient.getLiveSnapshot(2, 2);
            assertEquals(2, snapshot.recentReadings().size());
            assertEquals(2000L, snapshot.recentReadings().get(0).timeMs());
            assertEquals(3000L, snapshot.recentReadings().get(1).timeMs());
            assertEquals(2, snapshot.topSeverityEvents().size());
            assertEquals(VibrationClass.ABNORMAL, snapshot.topSeverityEvents().get(0).vibrationClass());
            assertNotNull(snapshot.latestEvent());
            assertEquals(3000L, snapshot.latestEvent().timeMs());

            Map<VibrationClass, Long> persistedCounts = remoteClient.getPersistedClassificationCounts();
            assertEquals(1L, persistedCounts.get(VibrationClass.BASELINE));
            assertEquals(1L, persistedCounts.get(VibrationClass.NORMAL));
            assertEquals(1L, persistedCounts.get(VibrationClass.ABNORMAL));

            List<VibrationReading> historicalReadings = remoteClient.getHistoricalReadings(10);
            assertEquals(3, historicalReadings.size());

            List<ClassificationEvent> historicalTop = remoteClient.getHistoricalTopSeverityEvents(10);
            assertEquals(3, historicalTop.size());
            assertEquals(VibrationClass.ABNORMAL, historicalTop.get(0).vibrationClass());
            assertTrue(historicalTop.get(0).severityScore() > historicalTop.get(1).severityScore());
        }
    }

    @Test
    void reconnectsRmiStubWhenServerRestarts() throws Exception {
        RmiConfig rmiConfig = new RmiConfig("127.0.0.1", rmiPort, serviceName);

        CollisionAlertServer firstServer = new CollisionAlertServer(
                rmiPort, serviceName, monitor, repository, processingService);
        firstServer.start();

        try (Esp32RmiBridge bridge = new Esp32RmiBridge("127.0.0.1", 0, rmiConfig)) {
            bridge.start();

            sendCsvLines(bridge.getTcpPort(), "1000,0,baseline,0.01,0.1");
            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 1L, Duration.ofSeconds(5));

            // Stop first RMI server and start a new one on the same port.
            firstServer.close();

            TelemetryMonitor monitor2 = new TelemetryMonitor(new DefaultSeverityCalculator());
            TelemetryProcessingService service2 = new TelemetryProcessingService(monitor2, repository);
            try (CollisionAlertServer secondServer = new CollisionAlertServer(
                    rmiPort, serviceName, monitor2, repository, service2)) {
                secondServer.start();

                sendCsvLines(bridge.getTcpPort(), "2000,2,abnormal,0.40,12.0");
                awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 2L, Duration.ofSeconds(5));

                assertEquals(1L, monitor2.getClassificationCounts().get(VibrationClass.ABNORMAL));
                assertEquals(2, repository.findRecentReadings(10).size());
            }
        } finally {
            firstServer.close();
        }
    }

    @Test
    void routesStatusFramesToUpdateMotorStatusWithoutPersistingReadings() throws Exception {
        RmiConfig rmiConfig = new RmiConfig("127.0.0.1", rmiPort, serviceName);

        try (CollisionAlertServer server = new CollisionAlertServer(
                rmiPort, serviceName, monitor, repository, processingService);
             Esp32RmiBridge bridge = new Esp32RmiBridge("127.0.0.1", 0, rmiConfig)) {

            server.start();
            bridge.start();

            sendCsvLines(bridge.getTcpPort(), "STATUS,15420,OFF,SENSOR_FAULT,0,1");

            Registry registry = LocateRegistry.getRegistry("127.0.0.1", rmiPort);
            CollisionAlertService remoteClient = (CollisionAlertService) registry.lookup(serviceName);

            awaitCondition(() -> {
                try {
                    return remoteClient.getLiveSnapshot(10, 10).latestMotorStatus() != null;
                } catch (Exception e) {
                    return false;
                }
            }, Duration.ofSeconds(3));

            DashboardSnapshot snapshot = remoteClient.getLiveSnapshot(10, 10);
            assertNotNull(snapshot.latestMotorStatus());
            assertNotNull(snapshot.latestMotorStatusUpdatedAt());
            assertEquals(MotorStatus.OFF, snapshot.latestMotorStatus().motorStatus());
            assertEquals(ProtectionState.SENSOR_FAULT, snapshot.latestMotorStatus().protectionState());
            assertEquals(0, snapshot.latestMotorStatus().pwm());
            assertTrue(snapshot.latestMotorStatus().latched());

            // STATUS frames must not create readings, events, or counts.
            assertTrue(snapshot.recentReadings().isEmpty());
            assertTrue(snapshot.topSeverityEvents().isEmpty());
            assertNull(snapshot.latestEvent());
            assertEquals(0L, totalCount(remoteClient.getPersistedClassificationCounts()));
            assertTrue(remoteClient.getHistoricalReadings(10).isEmpty());
        }
    }

    private static int findAvailablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void sendCsvLines(int port, String... lines) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port);
             BufferedWriter writer = new BufferedWriter(
                     new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
            for (String line : lines) {
                writer.write(line);
                writer.newLine();
            }
            writer.flush();
        }
    }

    private static long totalCount(Map<VibrationClass, Long> counts) {
        return counts.values().stream().mapToLong(Long::longValue).sum();
    }

    private static void awaitCondition(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNanos) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(15);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for async RMI/SQLite condition");
    }
}

