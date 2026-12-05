package com.edgeguard;

import com.edgeguard.config.AppConfig;
import com.edgeguard.config.RmiConfig;
import com.edgeguard.web.WebConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EdgeGuardBackendLauncherTest {

    @TempDir
    Path tempDir;

    @Test
    void startsRmiHttpAndTcpBridgeAndPersistsTelemetry() throws Exception {
        int rmiPort = findAvailablePort();
        Path dbPath = tempDir.resolve("data/edgeguard.db");
        AppConfig appConfig = new AppConfig("127.0.0.1", 0, dbPath);
        RmiConfig rmiConfig = new RmiConfig("127.0.0.1", rmiPort, "EdgeGuardLauncherTest-" + rmiPort);
        WebConfig webConfig = new WebConfig("127.0.0.1", 0, List.of("http://localhost:8080"));

        try (EdgeGuardBackendLauncher.RunningBackend backend =
                     EdgeGuardBackendLauncher.start(appConfig, rmiConfig, webConfig)) {
            assertTrue(backend.server().isRunning());
            assertTrue(backend.bridge().isRunning());
            assertTrue(backend.server().getHttpPort() > 0);
            assertTrue(backend.bridge().getTcpPort() > 0);

            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://127.0.0.1:" + backend.server().getHttpPort();

            HttpResponse<String> health = client.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertEquals("{\"status\":\"ok\"}", health.body());

            try (Socket socket = new Socket("127.0.0.1", backend.bridge().getTcpPort());
                 BufferedWriter writer = new BufferedWriter(
                         new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                writer.write("1000,2,abnormal,0.14,10.5\n");
                writer.flush();
            }

            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            String countsBody = "";
            while (System.nanoTime() < deadline) {
                HttpResponse<String> counts = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl + "/api/counts")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                countsBody = counts.body();
                if (countsBody.contains("\"ABNORMAL\":1")) {
                    break;
                }
                Thread.sleep(20);
            }
            assertEquals("{\"BASELINE\":0,\"NORMAL\":0,\"ABNORMAL\":1}", countsBody);
        }
    }

    private static int findAvailablePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}

