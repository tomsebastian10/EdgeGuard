package com.edgeguard.web;

import com.edgeguard.TelemetryProcessingService;
import com.edgeguard.analytics.DefaultSeverityCalculator;
import com.edgeguard.analytics.TelemetryMonitor;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.MotorProtectionStatus.MotorStatus;
import com.edgeguard.model.MotorProtectionStatus.ProtectionState;
import com.edgeguard.model.TelemetryPacket;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.persistence.SqliteConnectionProvider;
import com.edgeguard.persistence.SqliteTelemetryRepository;
import com.edgeguard.rmi.CollisionAlertServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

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

