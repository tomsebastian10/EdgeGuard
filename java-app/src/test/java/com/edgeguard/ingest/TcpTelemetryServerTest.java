package com.edgeguard.ingest;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.persistence.PersistenceException;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.persistence.TelemetryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class TcpTelemetryServerTest {

    @TempDir
    Path tempDir;

    private TelemetryMonitor monitor;
    private SqliteTelemetryRepository repository;
    private TelemetryProcessingService processingService;

    @BeforeEach
    void setUp() {
        SqliteConnectionProvider connectionProvider =
                new SqliteConnectionProvider(tempDir.resolve("tcp-test.db"));
        connectionProvider.initializeSchema();
        repository = new SqliteTelemetryRepository(connectionProvider);
        monitor = new TelemetryMonitor(new DefaultSeverityCalculator());
        processingService = new TelemetryProcessingService(monitor, repository);
    }

    @Test
    void receivesValidCsvAndPersistsScoredTelemetry() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            assertTrue(server.isRunning());
            assertTrue(server.getLocalPort() > 0);

            sendLines(server.getLocalPort(),
                    "1000,0,baseline,0.004,0.15",
                    "2000,2,abnormal,0.450,18.20"
            );

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 2L, Duration.ofSeconds(3));

            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.BASELINE));
            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.ABNORMAL));
            assertEquals(2, monitor.getRecentReadings().size());

            List<ClassificationEvent> persistedTop = repository.findTopSeverityEvents(5);
            assertEquals(2, persistedTop.size());
            assertEquals(VibrationClass.ABNORMAL, persistedTop.get(0).vibrationClass());
            assertTrue(persistedTop.get(0).severityScore() > persistedTop.get(1).severityScore());
        }
    }

    @Test
    void ignoresBlankAndMalformedLinesAndContinuesProcessing() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();

            sendLines(server.getLocalPort(),
                    "",
                    "   ",
                    "bad,csv,line",
                    "1000,2,normal,0.1,0.2",
                    "3000,1,normal,0.05,1.10"
            );

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 2L ||
                    totalCount(monitor.getClassificationCounts()) == 1L, Duration.ofSeconds(3));

            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.NORMAL));
            assertEquals(0L, monitor.getClassificationCounts().get(VibrationClass.ABNORMAL));
            assertEquals(1, repository.findRecentReadings(10).size());
            assertEquals(3000L, repository.findRecentReadings(10).get(0).timeMs());
        }
    }

    @Test
    void handlesMultipleClientsAndReconnections() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            Thread c1 = Thread.ofVirtual().start(() -> sendLinesUnchecked(port,
                    "100,0,baseline,0.01,0.1",
                    "200,1,normal,0.04,0.8"));
            Thread c2 = Thread.ofVirtual().start(() -> sendLinesUnchecked(port,
                    "300,2,abnormal,0.50,14.0",
                    "400,1,normal,0.03,0.7"));
            c1.join(3000);
            c2.join(3000);

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 4L, Duration.ofSeconds(3));

            // Reconnect a fresh client after previous clients disconnected.
            sendLines(port, "500,2,abnormal,0.60,16.0");

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 5L, Duration.ofSeconds(3));

            Map<VibrationClass, Long> counts = repository.getClassificationCounts();
            assertEquals(1L, counts.get(VibrationClass.BASELINE));
            assertEquals(2L, counts.get(VibrationClass.NORMAL));
            assertEquals(2L, counts.get(VibrationClass.ABNORMAL));
        }
    }

    @Test
    void isolatesPersistenceFailuresWithoutCrashingServer() throws Exception {
        TelemetryRepository failingRepository = new TelemetryRepository() {
            @Override
            public void save(TelemetryPacket packet) {
                throw new PersistenceException("Simulated disk failure");
            }

            @Override
            public List<VibrationReading> findRecentReadings(int limit) {
                return List.of();
            }

            @Override
            public List<ClassificationEvent> findTopSeverityEvents(int limit) {
                return List.of();
            }

            @Override
            public Map<VibrationClass, Long> getClassificationCounts() {
                return Map.of();
            }
        };

        TelemetryProcessingService resilientService = new TelemetryProcessingService(monitor, failingRepository);
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), resilientService)) {
            server.start();

            sendLines(server.getLocalPort(),
                    "1000,1,normal,0.05,0.9",
                    "2000,2,abnormal,0.40,12.0");

            awaitCondition(() -> totalCount(monitor.getClassificationCounts()) == 2L, Duration.ofSeconds(3));
            assertTrue(server.isRunning());
            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.NORMAL));
            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.ABNORMAL));
        }
    }

    @Test
    void shutsDownGracefully() throws Exception {
        TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService);
        server.start();
        int port = server.getLocalPort();
        assertTrue(server.isRunning());

        // Keep an idle client connected while shutting down.
        try (Socket idleClient = new Socket("127.0.0.1", port)) {
            assertTrue(idleClient.isConnected());
            server.close();
            assertFalse(server.isRunning());
        }

        // Subsequent connection attempts should fail after shutdown.
        assertThrows(IOException.class, () -> {
            try (Socket rejected = new Socket("127.0.0.1", port)) {
                rejected.getOutputStream().write('\n');
            }
        });
    }

    @Test
    void enforcesMaxConcurrentClientLimitAndCleansUpOnDisconnect() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(
                "127.0.0.1", 0, new CsvTelemetryParser(), processingService, 2, 5_000)) {
            server.start();
            int port = server.getLocalPort();
            assertEquals(2, server.getMaxClients());

            Socket c1 = new Socket("127.0.0.1", port);
            Socket c2 = new Socket("127.0.0.1", port);
            try {
                awaitCondition(() -> server.getActiveClientCount() == 2, Duration.ofSeconds(2));

                // 3rd connection should be closed immediately by the server.
                try (Socket c3 = new Socket("127.0.0.1", port)) {
                    c3.setSoTimeout(1000);
                    assertEquals(-1, c3.getInputStream().read());
                }
                assertEquals(2, server.getActiveClientCount());
            } finally {
                c1.close();
                c2.close();
            }

            awaitCondition(() -> server.getActiveClientCount() == 0, Duration.ofSeconds(2));

            // After cleanup, a new client can connect and submit valid telemetry.
            sendLines(port, "1000,1,normal,0.05,0.9");
            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 1L, Duration.ofSeconds(2));
        }
    }

    @Test
    void rejectsOversizedAndIncompleteLinesWithoutCrashing() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            String oversized = "1000,2,abnormal,0.14," + "9".repeat(TcpTelemetryServer.MAX_LINE_LENGTH + 40);
            sendLines(port,
                    oversized,
                    "2000,2,abnormal,0.14,10.5"
            );

            // Also send an incomplete line (EOF without trailing newline).
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.getOutputStream().write("3000,1,normal,0.05,1.0".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            }

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 1L, Duration.ofSeconds(2));
            assertEquals(1L, monitor.getClassificationCounts().get(VibrationClass.ABNORMAL));
            assertEquals(0L, monitor.getClassificationCounts().get(VibrationClass.NORMAL));
            assertTrue(server.isRunning());
        }
    }

    @Test
    void closesIdleClientAfterSocketReadTimeout() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(
                "127.0.0.1", 0, new CsvTelemetryParser(), processingService, 4, 200)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket idle = new Socket("127.0.0.1", port)) {
                idle.setSoTimeout(2000);
                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));
                // Server should close the idle socket after ~200ms timeout.
                assertEquals(-1, idle.getInputStream().read());
            }

            awaitCondition(() -> server.getActiveClientCount() == 0, Duration.ofSeconds(2));
            assertTrue(server.isRunning());
        }
    }

    private static void sendLines(int port, String... lines) throws IOException {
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

    private static void sendLinesUnchecked(int port, String... lines) {
        try {
            sendLines(port, lines);
        } catch (IOException e) {
            throw new RuntimeException(e);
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
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for async condition");
    }
}

