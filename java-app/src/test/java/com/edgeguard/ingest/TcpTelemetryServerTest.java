package com.edgeguard.ingest;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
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

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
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

            awaitCondition(() -> totalCount(repository.getClassificationCounts()) == 1L, Duration.ofSeconds(3));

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

    @Test
    void deliversCommandAndCorrelatesAckOverBidirectionalTcp() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            // Sending without a connected client must fail immediately.
            assertThrows(IOException.class,
                    () -> server.sendCommand(MotorCommand.start(1L), Duration.ofMillis(200)));

            try (Socket espClient = new Socket("127.0.0.1", port);
                 BufferedReader in = new BufferedReader(
                         new InputStreamReader(espClient.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(espClient.getOutputStream(), StandardCharsets.UTF_8))) {
                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));

                out.write("100,0,baseline,0.01,0.1\n");
                out.flush();
                awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));

                Thread responder = Thread.ofVirtual().start(() -> {
                    try {
                        String cmdLine = in.readLine();
                        assertEquals("CMD,7,SET_PWM,180", cmdLine);
                        // Send a malformed ACK first, then the valid correlated ACK.
                        out.write("ACK,bad,frame\n");
                        out.write("ACK,7,ACCEPTED,ok,RUNNING,NORMAL,180,180,0\n");
                        out.flush();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });

                CommandAck ack = server.sendCommand(MotorCommand.setPwm(7L, 180), Duration.ofSeconds(2));
                responder.join(2000);

                assertEquals(7L, ack.seq());
                assertTrue(ack.accepted());
                assertEquals(MotorStatus.RUNNING, ack.motorStatus().motorStatus());
                assertEquals(ProtectionState.NORMAL, ack.motorStatus().protectionState());
                assertEquals(180, ack.motorStatus().pwm());
                assertEquals(180, ack.requestedPwm());
                assertEquals(0, server.getPendingCommandCount());
            }
        }
    }

    @Test
    void cleansUpPendingCommandsOnAckTimeoutAndDisconnect() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket silentClient = new Socket("127.0.0.1", port);
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(silentClient.getOutputStream(), StandardCharsets.UTF_8))) {
                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));
                out.write("100,0,baseline,0.01,0.1\n");
                out.flush();
                awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));

                assertThrows(TimeoutException.class,
                        () -> server.sendCommand(MotorCommand.stop(10L), Duration.ofMillis(120)));
                assertEquals(0, server.getPendingCommandCount());
            }

            awaitCondition(() -> server.getActiveClientCount() == 0, Duration.ofSeconds(2));
            assertEquals(0, server.getPendingCommandCount());
        }
    }

    @Test
    void rejectsCommandsWhenOnlyUnverifiedClientsAreConnected() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket unverified = new Socket("127.0.0.1", port);
                 BufferedWriter out = new BufferedWriter(
                         new OutputStreamWriter(unverified.getOutputStream(), StandardCharsets.UTF_8))) {
                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));

                // Malformed line must not identify the client either.
                out.write("NOT,VALID,TELEMETRY\n");
                out.flush();

                assertThrows(IOException.class,
                        () -> server.sendCommand(MotorCommand.start(1L), Duration.ofMillis(200)));
                assertEquals(0, server.getPendingCommandCount());
            }
        }
    }

    @Test
    void clientBCannotAckCommandSentToClientA() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket clientA = new Socket("127.0.0.1", port);
                 BufferedReader inA = new BufferedReader(
                         new InputStreamReader(clientA.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter outA = new BufferedWriter(
                         new OutputStreamWriter(clientA.getOutputStream(), StandardCharsets.UTF_8));
                 Socket clientB = new Socket("127.0.0.1", port);
                 BufferedWriter outB = new BufferedWriter(
                         new OutputStreamWriter(clientB.getOutputStream(), StandardCharsets.UTF_8))) {
                awaitCondition(() -> server.getActiveClientCount() == 2, Duration.ofSeconds(2));

                // Identify client A only.
                outA.write("100,0,baseline,0.01,0.1\n");
                outA.flush();
                awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));

                Thread responder = Thread.ofVirtual().start(() -> {
                    try {
                        String cmd = inA.readLine();
                        assertEquals("CMD,21,SET_PWM,150", cmd);
                        // Client B attempts to spoof the ACK for seq=21; must be ignored.
                        outB.write("ACK,21,REJECTED,spoof,OFF,ABNORMAL,0,150,1\n");
                        outB.flush();
                        Thread.sleep(60);
                        // Real client A sends the genuine ACK.
                        outA.write("ACK,21,ACCEPTED,ok,RUNNING,NORMAL,150,150,0\n");
                        outA.flush();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

                CommandAck ack = server.sendCommand(MotorCommand.setPwm(21L, 150), Duration.ofSeconds(2));
                responder.join(2000);

                assertTrue(ack.accepted());
                assertEquals("ok", ack.reason());
                assertEquals(150, ack.motorStatus().pwm());
                assertEquals(0, server.getPendingCommandCount());
            }
        }
    }

    @Test
    void newlyConnectedUnverifiedClientCannotHijackCommandTarget() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket espClient = new Socket("127.0.0.1", port);
                 BufferedReader espIn = new BufferedReader(
                         new InputStreamReader(espClient.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter espOut = new BufferedWriter(
                         new OutputStreamWriter(espClient.getOutputStream(), StandardCharsets.UTF_8))) {
                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));

                espOut.write("100,0,baseline,0.01,0.1\n");
                espOut.flush();
                awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));

                // Connect a second unverified diagnostic socket after the ESP32 is identified.
                try (Socket diagnosticClient = new Socket("127.0.0.1", port)) {
                    awaitCondition(() -> server.getActiveClientCount() == 2, Duration.ofSeconds(2));

                    Thread responder = Thread.ofVirtual().start(() -> {
                        try {
                            String cmd = espIn.readLine();
                            assertEquals("CMD,31,START", cmd);
                            espOut.write("ACK,31,ACCEPTED,ok,RUNNING,NORMAL,120,120,0\n");
                            espOut.flush();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });

                    CommandAck ack = server.sendCommand(MotorCommand.start(31L), Duration.ofSeconds(2));
                    responder.join(2000);
                    assertTrue(ack.accepted());
                    assertEquals(31L, ack.seq());
                }
            }
        }
    }

    @Test
    void targetDisconnectFailsPendingCommandImmediatelyWhileOtherClientRemains() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket otherClient = new Socket("127.0.0.1", port)) {
                Socket targetClient = new Socket("127.0.0.1", port);
                BufferedReader targetIn = new BufferedReader(
                        new InputStreamReader(targetClient.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter targetOut = new BufferedWriter(
                        new OutputStreamWriter(targetClient.getOutputStream(), StandardCharsets.UTF_8));

                awaitCondition(() -> server.getActiveClientCount() == 2, Duration.ofSeconds(2));
                targetOut.write("100,0,baseline,0.01,0.1\n");
                targetOut.flush();
                awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));

                CountDownLatch commandReceived = new CountDownLatch(1);
                Thread disconnector = Thread.ofVirtual().start(() -> {
                    try {
                        assertEquals("CMD,41,STOP", targetIn.readLine());
                        commandReceived.countDown();
                        targetClient.close();
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                });

                long startNanos = System.nanoTime();
                // Use a long timeout (5s) so only immediate disconnect failure passes quickly.
                IOException ex = assertThrows(IOException.class,
                        () -> server.sendCommand(MotorCommand.stop(41L), Duration.ofSeconds(5)));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                disconnector.join(2000);

                assertTrue(commandReceived.await(1, TimeUnit.SECONDS));
                assertTrue(elapsedMs < 2000, "Expected fast failure on disconnect, took " + elapsedMs + " ms");
                assertTrue(ex.getMessage().contains("disconnected"));
                assertEquals(0, server.getPendingCommandCount());
                assertEquals(1, server.getActiveClientCount());
            }
        }
    }

    @Test
    void unverifiedClientCannotBecomeFallbackTargetWhenIdentifiedClientDisconnects() throws Exception {
        try (TcpTelemetryServer server = new TcpTelemetryServer(0, new CsvTelemetryParser(), processingService)) {
            server.start();
            int port = server.getLocalPort();

            try (Socket unverified = new Socket("127.0.0.1", port)) {
                try (Socket espClient = new Socket("127.0.0.1", port);
                     BufferedWriter espOut = new BufferedWriter(
                             new OutputStreamWriter(espClient.getOutputStream(), StandardCharsets.UTF_8))) {
                    awaitCondition(() -> server.getActiveClientCount() == 2, Duration.ofSeconds(2));
                    espOut.write("100,0,baseline,0.01,0.1\n");
                    espOut.flush();
                    awaitCondition(() -> monitor.getRecentReadings().size() == 1, Duration.ofSeconds(2));
                }

                awaitCondition(() -> server.getActiveClientCount() == 1, Duration.ofSeconds(2));
                assertThrows(IOException.class,
                        () -> server.sendCommand(MotorCommand.start(51L), Duration.ofMillis(200)));
            }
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

