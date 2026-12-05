package com.edgeguard.web;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.rmi.CollisionAlertServer;
import com.edgeguard.rmi.MotorCommandTarget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.io.NotSerializableException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.rmi.NoSuchObjectException;
import java.rmi.RemoteException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class EdgeGuardHttpServerTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-05T02:40:00Z");
    private static final String ALLOWED_ORIGIN = "http://localhost:5500";

    @TempDir
    Path tempDir;

    private CollisionAlertServer server;
    private HttpClient httpClient;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        SqliteConnectionProvider connectionProvider =
                new SqliteConnectionProvider(tempDir.resolve("http-test.db"));
        connectionProvider.initializeSchema();
        SqliteTelemetryRepository repository = new SqliteTelemetryRepository(connectionProvider);
        TelemetryMonitor monitor = new TelemetryMonitor(new DefaultSeverityCalculator());
        TelemetryProcessingService processingService = new TelemetryProcessingService(monitor, repository);

        int rmiPort = findAvailablePort();
        WebConfig webConfig = new WebConfig("127.0.0.1", 0, List.of(ALLOWED_ORIGIN));
        server = new CollisionAlertServer(
                rmiPort, "EdgeGuardHttpTest-" + rmiPort, monitor, repository, processingService, webConfig);
        server.start();

        assertTrue(server.getHttpPort() > 0);
        baseUrl = "http://127.0.0.1:" + server.getHttpPort();
        httpClient = HttpClient.newHttpClient();

        server.submitTelemetry(packet(1000L, VibrationClass.BASELINE, 0.01, 0.1));
        server.submitTelemetry(packet(2000L, VibrationClass.ABNORMAL, 0.14, 10.5));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void servesHealthLiveReadingsTopEventsAndCounts() throws Exception {
        HttpResponse<String> health = get("/api/health", ALLOWED_ORIGIN);
        assertEquals(200, health.statusCode());
        assertEquals("{\"status\":\"ok\"}", health.body());
        assertEquals(ALLOWED_ORIGIN, health.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

        HttpResponse<String> live = get("/api/live?recentLimit=1&topLimit=1", ALLOWED_ORIGIN);
        assertEquals(200, live.statusCode());
        assertTrue(live.body().contains("\"latestEvent\":{\"timeMs\":2000"));
        assertTrue(live.body().contains("\"latestMotorStatus\":null"));
        assertTrue(live.body().contains("\"latestMotorStatusUpdatedAt\":null"));
        assertTrue(live.body().contains("\"classificationCounts\":{\"BASELINE\":1,\"NORMAL\":0,\"ABNORMAL\":1}"));

        HttpResponse<String> readings = get("/api/readings?limit=2", ALLOWED_ORIGIN);
        assertEquals(200, readings.statusCode());
        assertTrue(readings.body().contains("\"timeMs\":1000"));
        assertTrue(readings.body().contains("\"timeMs\":2000"));

        HttpResponse<String> top = get("/api/events/top?limit=1", ALLOWED_ORIGIN);
        assertEquals(200, top.statusCode());
        assertTrue(top.body().contains("\"vibrationClass\":\"ABNORMAL\""));
        assertFalse(top.body().contains("\"vibrationClass\":\"BASELINE\""));

        HttpResponse<String> counts = get("/api/counts", ALLOWED_ORIGIN);
        assertEquals(200, counts.statusCode());
        assertEquals("{\"BASELINE\":1,\"NORMAL\":0,\"ABNORMAL\":1}", counts.body());
    }

    @Test
    void preservesCachedMotorStatusWhenFiveColumnPacketArrives() throws Exception {
        MotorProtectionStatus motorStatus = new MotorProtectionStatus(
                MotorStatus.OFF, ProtectionState.ABNORMAL, 0, true);
        server.submitTelemetry(new TelemetryPacket(
                new VibrationReading(3000L, 0.25, 11.0, BASE_TIME.plusMillis(3000)),
                new ClassificationEvent(3000L, VibrationClass.ABNORMAL, BASE_TIME.plusMillis(3000)),
                motorStatus));
        server.submitTelemetry(packet(4000L, VibrationClass.NORMAL, 0.04, 0.5));

        HttpResponse<String> liveAfter = get("/api/live?recentLimit=2&topLimit=2", ALLOWED_ORIGIN);
        assertEquals(200, liveAfter.statusCode());
        assertTrue(liveAfter.body().contains("\"latestEvent\":{\"timeMs\":4000"));
        assertTrue(liveAfter.body().contains(
                "\"latestMotorStatus\":{\"motorStatus\":\"OFF\",\"protectionState\":\"ABNORMAL\",\"pwm\":0,\"latched\":true}"));
        assertFalse(liveAfter.body().contains("\"latestMotorStatusUpdatedAt\":null"));

        // STATUS update path also updates latestMotorStatus and latestMotorStatusUpdatedAt.
        server.updateMotorStatus(new MotorProtectionStatus(
                MotorStatus.OFF, ProtectionState.SENSOR_FAULT, 0, true));
        HttpResponse<String> liveAfterStatus = get("/api/live?recentLimit=2&topLimit=2", ALLOWED_ORIGIN);
        assertEquals(200, liveAfterStatus.statusCode());
        assertTrue(liveAfterStatus.body().contains("\"protectionState\":\"SENSOR_FAULT\""));
        assertFalse(liveAfterStatus.body().contains("\"latestMotorStatusUpdatedAt\":null"));
    }

    @Test
    void handlesCorsPreflightForAllowedAndDisallowedOrigins() throws Exception {
        HttpRequest allowedPreflight = HttpRequest.newBuilder(URI.create(baseUrl + "/api/live"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", ALLOWED_ORIGIN)
                .build();
        HttpResponse<String> allowedRes = httpClient.send(allowedPreflight, HttpResponse.BodyHandlers.ofString());
        assertEquals(204, allowedRes.statusCode());
        assertEquals(ALLOWED_ORIGIN, allowedRes.headers().firstValue("Access-Control-Allow-Origin").orElse(""));

        HttpRequest blockedPreflight = HttpRequest.newBuilder(URI.create(baseUrl + "/api/live"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://untrusted.example.com")
                .build();
        HttpResponse<String> blockedRes = httpClient.send(blockedPreflight, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, blockedRes.statusCode());
        assertTrue(blockedRes.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
    }

    @Test
    void returns400ForInvalidParams404ForUnknownPathAnd405ForPost() throws Exception {
        assertEquals(400, get("/api/readings?limit=0", ALLOWED_ORIGIN).statusCode());
        assertEquals(400, get("/api/readings?limit=abc", ALLOWED_ORIGIN).statusCode());
        assertEquals(400, get("/api/readings?limit=9999", ALLOWED_ORIGIN).statusCode());
        assertEquals(400, get("/api/counts?extra=1", ALLOWED_ORIGIN).statusCode());
        assertEquals(404, get("/api/does-not-exist", ALLOWED_ORIGIN).statusCode());

        HttpRequest postReq = HttpRequest.newBuilder(URI.create(baseUrl + "/api/counts"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> postRes = httpClient.send(postReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, postRes.statusCode());

        HttpResponse<String> getCommandRes = get("/api/motor/command", ALLOWED_ORIGIN);
        assertEquals(405, getCommandRes.statusCode());
        assertEquals("POST, OPTIONS", getCommandRes.headers().firstValue("Allow").orElse(""));
    }

    @Test
    void motorCommandFailsClosed503WhenServerTokenIsMissing() throws Exception {
        // Default setUp() server has controlToken == null.
        HttpResponse<String> noHeader = postCommand(baseUrl, "{\"type\":\"START\"}", ALLOWED_ORIGIN, null);
        assertEquals(503, noHeader.statusCode());

        HttpResponse<String> withHeader = postCommand(
                baseUrl, "{\"type\":\"START\"}", ALLOWED_ORIGIN, "Bearer " + UUID.randomUUID());
        assertEquals(503, withHeader.statusCode());
    }

    @Test
    void motorCommandRequiresValidBearerTokenEvenFromAllowedOrigin() throws Exception {
        String controlToken = UUID.randomUUID().toString();
        try (TestHttpEnv env = startConfiguredHttpEnv(List.of(ALLOWED_ORIGIN), controlToken)) {
            // Missing Authorization header -> 401
            HttpResponse<String> missing = postCommand(env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, null);
            assertEquals(401, missing.statusCode());
            assertEquals("Bearer", missing.headers().firstValue("WWW-Authenticate").orElse(""));

            // Non-Bearer scheme -> 401
            HttpResponse<String> basic = postCommand(
                    env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, "Basic dXNlcjpwYXNz");
            assertEquals(401, basic.statusCode());

            // Empty Bearer token -> 401
            HttpResponse<String> emptyBearer = postCommand(
                    env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, "Bearer   ");
            assertEquals(401, emptyBearer.statusCode());

            // Wrong token -> 401
            HttpResponse<String> wrong = postCommand(
                    env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, "Bearer " + UUID.randomUUID());
            assertEquals(401, wrong.statusCode());

            // Duplicate Authorization headers (valid + invalid, invalid + valid, valid + valid) -> 401
            String validHeader = "Bearer " + controlToken;
            String invalidHeader = "Bearer " + UUID.randomUUID();

            HttpRequest dupValidFirst = HttpRequest.newBuilder(URI.create(env.baseUrl() + "/api/motor/command"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"START\"}"))
                    .header("Content-Type", "application/json")
                    .header("Origin", ALLOWED_ORIGIN)
                    .header("Authorization", validHeader)
                    .header("Authorization", invalidHeader)
                    .build();
            assertEquals(401, httpClient.send(dupValidFirst, HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpRequest dupInvalidFirst = HttpRequest.newBuilder(URI.create(env.baseUrl() + "/api/motor/command"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"START\"}"))
                    .header("Content-Type", "application/json")
                    .header("Origin", ALLOWED_ORIGIN)
                    .header("Authorization", invalidHeader)
                    .header("Authorization", validHeader)
                    .build();
            assertEquals(401, httpClient.send(dupInvalidFirst, HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpRequest dupBothValid = HttpRequest.newBuilder(URI.create(env.baseUrl() + "/api/motor/command"))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"START\"}"))
                    .header("Content-Type", "application/json")
                    .header("Origin", ALLOWED_ORIGIN)
                    .header("Authorization", validHeader)
                    .header("Authorization", validHeader)
                    .build();
            assertEquals(401, httpClient.send(dupBothValid, HttpResponse.BodyHandlers.ofString()).statusCode());

            // Existing GET endpoints remain accessible without Authorization.
            HttpResponse<String> health = httpClient.send(
                    HttpRequest.newBuilder(URI.create(env.baseUrl() + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
        }
    }

    @Test
    void motorCommandRejectsMalformedJsonAndInvalidPayloadsWith400() throws Exception {
        String controlToken = UUID.randomUUID().toString();
        String auth = "Bearer " + controlToken;
        try (TestHttpEnv env = startConfiguredHttpEnv(List.of(ALLOWED_ORIGIN), controlToken)) {
            List<String> invalidPayloads = List.of(
                    "",
                    "not json",
                    "{}",
                    "{\"type\":\"RESET\"}",
                    "{\"type\":123}",
                    "{\"type\":\"SET_PWM\"}",
                    "{\"type\":\"SET_PWM\",\"pwm\":null}",
                    "{\"type\":\"SET_PWM\",\"pwm\":-1}",
                    "{\"type\":\"SET_PWM\",\"pwm\":256}",
                    "{\"type\":\"SET_PWM\",\"pwm\":12.5}",
                    "{\"type\":\"SET_PWM\",\"pwm\":\"180\"}",
                    "{\"type\":\"START\",\"pwm\":100}",
                    "{\"type\":\"STOP\",\"pwm\":0}",
                    "{\"type\":\"START\",\"extra\":true}",
                    "{\"type\":\"START\"} trailing"
            );

            for (String payload : invalidPayloads) {
                HttpResponse<String> res = postCommand(env.baseUrl(), payload, ALLOWED_ORIGIN, auth);
                assertEquals(400, res.statusCode(), "Expected 400 for payload: " + payload);
            }

            // Oversized body (> 1024 bytes) -> 400
            String oversized = "{\"type\":\"START\",\"pad\":\"" + "a".repeat(1200) + "\"}";
            assertEquals(400, postCommand(env.baseUrl(), oversized, ALLOWED_ORIGIN, auth).statusCode());
        }
    }

    @Test
    void motorCommandDispatchesStartStopAndSetPwmAndMapsRmiErrors() throws Exception {
        String controlToken = UUID.randomUUID().toString();
        String auth = "Bearer " + controlToken;
        try (TestHttpEnv env = startConfiguredHttpEnv(List.of(ALLOWED_ORIGIN), controlToken)) {
            // No command target registered yet -> 503
            HttpResponse<String> noTarget = postCommand(env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, auth);
            assertEquals(503, noTarget.statusCode());

            // Register a controllable target
            AtomicReference<MotorCommand> lastCommand = new AtomicReference<>();
            AtomicReference<MotorCommandTarget> behavior = new AtomicReference<>((cmd, timeoutMs) -> {
                lastCommand.set(cmd);
                int pwm = cmd.type() == MotorCommand.CommandType.SET_PWM
                        ? cmd.pwm()
                        : (cmd.type() == MotorCommand.CommandType.START ? 128 : 0);
                MotorStatus ms = cmd.type() == MotorCommand.CommandType.STOP ? MotorStatus.OFF : MotorStatus.RUNNING;
                return new CommandAck(cmd.seq(), true, "ok",
                        new MotorProtectionStatus(ms, ProtectionState.NORMAL, pwm, false), pwm);
            });
            env.server().registerCommandTarget((cmd, timeoutMs) -> behavior.get().executeCommand(cmd, timeoutMs));

            // Valid START -> 200
            HttpResponse<String> startRes = postCommand(env.baseUrl(), "{\"type\":\"START\"}", ALLOWED_ORIGIN, auth);
            assertEquals(200, startRes.statusCode());
            assertTrue(startRes.body().contains("\"accepted\":true"));
            assertEquals(MotorCommand.CommandType.START, lastCommand.get().type());
            assertNull(lastCommand.get().pwm());

            // Valid SET_PWM -> 200
            HttpResponse<String> pwmRes = postCommand(
                    env.baseUrl(), "{\"type\":\"SET_PWM\",\"pwm\":200}", ALLOWED_ORIGIN, auth);
            assertEquals(200, pwmRes.statusCode());
            assertTrue(pwmRes.body().contains("\"requestedPwm\":200"));
            assertEquals(MotorCommand.CommandType.SET_PWM, lastCommand.get().type());
            assertEquals(200, lastCommand.get().pwm());

            // Valid STOP -> 200
            HttpResponse<String> stopRes = postCommand(
                    env.baseUrl(), "{\"type\":\"STOP\",\"pwm\":null}", ALLOWED_ORIGIN, auth);
            assertEquals(200, stopRes.statusCode());
            assertEquals(MotorCommand.CommandType.STOP, lastCommand.get().type());

            // Timeout -> 504
            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Timed out waiting for ESP32 ACK", new TimeoutException("timeout"));
            });
            HttpResponse<String> timeoutRes = postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth);
            assertEquals(504, timeoutRes.statusCode());

            // Unavailable / disconnected TCP client -> 503
            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Failed to deliver command", new IOException("No identified ESP32 client connected"));
            });
            HttpResponse<String> unavailableRes = postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth);
            assertEquals(503, unavailableRes.statusCode());

            // Unexported / unreachable RMI callback -> 503
            behavior.set((cmd, timeoutMs) -> {
                throw new NoSuchObjectException("object not exported");
            });
            assertEquals(503, postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth).statusCode());

            // Unexpected serialization / EOF / unrelated IOException -> 500
            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Marshal error", new NotSerializableException("BadType"));
            });
            assertEquals(500, postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth).statusCode());

            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Stream EOF", new EOFException("unexpected EOF"));
            });
            assertEquals(500, postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth).statusCode());

            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Unrelated I/O failure", new IOException("disk read error"));
            });
            assertEquals(500, postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth).statusCode());

            // Unexpected internal error -> 500
            behavior.set((cmd, timeoutMs) -> {
                throw new RemoteException("Unexpected internal failure");
            });
            HttpResponse<String> internalRes = postCommand(env.baseUrl(), "{\"type\":\"STOP\"}", ALLOWED_ORIGIN, auth);
            assertEquals(500, internalRes.statusCode());
        }
    }

    @Test
    void corsAllowsPostAndAuthorizationOnlyForConfiguredOriginAndNeverWildcard() throws Exception {
        String githubPagesOrigin = "https://example.github.io";
        String controlToken = UUID.randomUUID().toString();

        try (TestHttpEnv pagesEnv = startConfiguredHttpEnv(List.of(githubPagesOrigin), controlToken)) {
            HttpRequest pagesPreflight = HttpRequest.newBuilder(URI.create(pagesEnv.baseUrl() + "/api/motor/command"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", githubPagesOrigin)
                    .build();
            HttpResponse<String> pagesRes = httpClient.send(pagesPreflight, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, pagesRes.statusCode());
            assertEquals(githubPagesOrigin, pagesRes.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            assertTrue(pagesRes.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("POST"));
            assertTrue(pagesRes.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Authorization"));

            HttpRequest evilPreflight = HttpRequest.newBuilder(URI.create(pagesEnv.baseUrl() + "/api/motor/command"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", "https://attacker.example.com")
                    .build();
            HttpResponse<String> evilRes = httpClient.send(evilPreflight, HttpResponse.BodyHandlers.ofString());
            assertEquals(403, evilRes.statusCode());
        }

        try (TestHttpEnv wildcardEnv = startConfiguredHttpEnv(List.of("*"), controlToken)) {
            HttpRequest wildcardPreflight = HttpRequest.newBuilder(URI.create(wildcardEnv.baseUrl() + "/api/motor/command"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", "https://any.example.com")
                    .build();
            HttpResponse<String> wildcardRes = httpClient.send(wildcardPreflight, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, wildcardRes.statusCode());
            assertEquals("*", wildcardRes.headers().firstValue("Access-Control-Allow-Origin").orElse(""));
            assertFalse(wildcardRes.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("POST"));
            assertFalse(wildcardRes.headers().firstValue("Access-Control-Allow-Headers").orElse("").contains("Authorization"));
        }
    }

    private HttpResponse<String> postCommand(
            String targetBaseUrl, String body, String origin, String authorizationHeader)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(targetBaseUrl + "/api/motor/command"))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (authorizationHeader != null) {
            builder.header("Authorization", authorizationHeader);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private TestHttpEnv startConfiguredHttpEnv(List<String> origins, String controlToken) throws Exception {
        SqliteConnectionProvider provider =
                new SqliteConnectionProvider(tempDir.resolve("http-c2-" + UUID.randomUUID() + ".db"));
        provider.initializeSchema();
        SqliteTelemetryRepository repo = new SqliteTelemetryRepository(provider);
        TelemetryMonitor mon = new TelemetryMonitor(new DefaultSeverityCalculator());
        TelemetryProcessingService svc = new TelemetryProcessingService(mon, repo);
        int rmiPort = findAvailablePort();
        WebConfig cfg = new WebConfig("127.0.0.1", 0, origins, controlToken);
        CollisionAlertServer srv = new CollisionAlertServer(
                rmiPort, "EdgeGuardHttpC2-" + rmiPort, mon, repo, svc, cfg);
        srv.start();
        return new TestHttpEnv(srv, "http://127.0.0.1:" + srv.getHttpPort());
    }

    private record TestHttpEnv(CollisionAlertServer server, String baseUrl) implements AutoCloseable {
        @Override
        public void close() {
            server.close();
        }
    }

    private HttpResponse<String> get(String path, String origin) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .GET()
                .header("Origin", origin)
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static TelemetryPacket packet(long timeMs, VibrationClass vc, double accStd, double gyroStd) {
        Instant ts = BASE_TIME.plusMillis(timeMs);
        return new TelemetryPacket(
                new VibrationReading(timeMs, accStd, gyroStd, ts),
                new ClassificationEvent(timeMs, vc, ts)
        );
    }

    private static int findAvailablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}

