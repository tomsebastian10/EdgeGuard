package com.edgeguard.web;

import com.edgeguard.model.CommandAck;
import com.edgeguard.rmi.CollisionAlertService;
import com.edgeguard.web.MotorCommandRequestParser.InvalidCommandRequestException;
import com.edgeguard.web.MotorCommandRequestParser.ParsedMotorCommand;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.rmi.ConnectException;
import java.rmi.ConnectIOException;
import java.rmi.NoSuchObjectException;
import java.rmi.RemoteException;
import java.rmi.UnknownHostException;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight JDK {@link HttpServer} exposing EdgeGuard telemetry over REST + JSON
 * with configurable CORS and Java 25 virtual-thread request handling.
 */
public final class EdgeGuardHttpServer implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(EdgeGuardHttpServer.class.getName());

    private static final int DEFAULT_RECENT_LIMIT = 30;
    private static final int DEFAULT_TOP_LIMIT = 20;
    private static final int DEFAULT_READINGS_LIMIT = 50;
    private static final int MAX_LIMIT = 500;
    private static final int MAX_COMMAND_BODY_BYTES = 1024;
    private static final String MOTOR_COMMAND_PATH = "/api/motor/command";

    private final WebConfig config;
    private final CollisionAlertService service;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile HttpServer server;
    private volatile ExecutorService executor;

    public EdgeGuardHttpServer(WebConfig config, CollisionAlertService service) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            throw new IllegalStateException("EdgeGuardHttpServer is already running");
        }

        HttpServer httpServer = HttpServer.create(
                new InetSocketAddress(config.bindAddress(), config.port()), 0);
        ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
        httpServer.setExecutor(virtualExecutor);
        httpServer.createContext("/", this::handleRequest);
        httpServer.start();

        this.server = httpServer;
        this.executor = virtualExecutor;
        this.running.set(true);

        LOGGER.log(Level.INFO, "EdgeGuardHttpServer listening on http://{0}:{1}",
                new Object[]{config.bindAddress(), String.valueOf(httpServer.getAddress().getPort())});
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getLocalPort() {
        HttpServer s = this.server;
        return s != null ? s.getAddress().getPort() : -1;
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            boolean corsAllowed = applyCorsHeaders(exchange);

            if ("OPTIONS".equalsIgnoreCase(method)) {
                if (!corsAllowed) {
                    sendJson(exchange, 403, JsonSerializer.error("Origin not allowed"));
                } else {
                    exchange.sendResponseHeaders(204, -1);
                }
                return;
            }

            if (MOTOR_COMMAND_PATH.equals(path)) {
                if (!"POST".equalsIgnoreCase(method)) {
                    exchange.getResponseHeaders().set("Allow", "POST, OPTIONS");
                    sendJson(exchange, 405, JsonSerializer.error("Method not allowed: " + method));
                    return;
                }
                handleMotorCommand(exchange);
                return;
            }

            if (!"GET".equalsIgnoreCase(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, OPTIONS");
                sendJson(exchange, 405, JsonSerializer.error("Method not allowed: " + method));
                return;
            }

            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/health" -> {
                    validateAllowedParams(query, Set.of());
                    sendJson(exchange, 200, JsonSerializer.healthOk());
                }
                case "/api/live" -> {
                    validateAllowedParams(query, Set.of("recentLimit", "topLimit"));
                    int recentLimit = parsePositiveInt(query.get("recentLimit"), "recentLimit", DEFAULT_RECENT_LIMIT);
                    int topLimit = parsePositiveInt(query.get("topLimit"), "topLimit", DEFAULT_TOP_LIMIT);
                    sendJson(exchange, 200, JsonSerializer.toJson(service.getLiveSnapshot(recentLimit, topLimit)));
                }
                case "/api/readings" -> {
                    validateAllowedParams(query, Set.of("limit"));
                    int limit = parsePositiveInt(query.get("limit"), "limit", DEFAULT_READINGS_LIMIT);
                    sendJson(exchange, 200, JsonSerializer.toReadingsJson(service.getHistoricalReadings(limit)));
                }
                case "/api/events/top" -> {
                    validateAllowedParams(query, Set.of("limit"));
                    int limit = parsePositiveInt(query.get("limit"), "limit", DEFAULT_TOP_LIMIT);
                    sendJson(exchange, 200, JsonSerializer.toEventsJson(service.getHistoricalTopSeverityEvents(limit)));
                }
                case "/api/counts" -> {
                    validateAllowedParams(query, Set.of());
                    sendJson(exchange, 200, JsonSerializer.toJson(service.getPersistedClassificationCounts()));
                }
                default -> sendJson(exchange, 404, JsonSerializer.error("Not found: " + path));
            }
        } catch (BadRequestException | InvalidCommandRequestException e) {
            sendJson(exchange, 400, JsonSerializer.error(e.getMessage()));
        } catch (RemoteException | RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Error handling HTTP request " + exchange.getRequestURI(), e);
            sendJson(exchange, 500, JsonSerializer.error("Internal server error"));
        } finally {
            exchange.close();
        }
    }

    private void handleMotorCommand(HttpExchange exchange)
            throws IOException, InvalidCommandRequestException, BadRequestException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        validateAllowedParams(query, Set.of());

        String expectedToken = config.controlToken();
        if (expectedToken == null || expectedToken.isBlank()) {
            sendJson(exchange, 503, JsonSerializer.error("Motor control is not configured"));
            return;
        }

        List<String> authHeaders = exchange.getRequestHeaders().get("Authorization");
        if (authHeaders == null || authHeaders.size() != 1
                || !isAuthorizedBearerToken(authHeaders.get(0), expectedToken)) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
            sendJson(exchange, 401, JsonSerializer.error("Unauthorized"));
            return;
        }

        String rawBody = readBoundedBody(exchange.getRequestBody(), MAX_COMMAND_BODY_BYTES);
        ParsedMotorCommand parsed = MotorCommandRequestParser.parse(rawBody);

        try {
            CommandAck ack = service.sendMotorCommand(parsed.type(), parsed.pwm());
            sendJson(exchange, 200, JsonSerializer.toJson(ack));
        } catch (RemoteException e) {
            if (hasCause(e, TimeoutException.class)) {
                sendJson(exchange, 504, JsonSerializer.error("Timed out waiting for ESP32 command acknowledgement"));
                return;
            }
            if (isUnavailableTargetError(e)) {
                sendJson(exchange, 503, JsonSerializer.error("ESP32 command target unavailable"));
                return;
            }
            LOGGER.log(Level.SEVERE, "Unexpected RMI error dispatching motor command", e);
            sendJson(exchange, 500, JsonSerializer.error("Internal server error"));
        }
    }

    private static boolean isAuthorizedBearerToken(String authorizationHeader, String expectedToken) {
        if (authorizationHeader == null) {
            return false;
        }
        String trimmed = authorizationHeader.trim();
        if (trimmed.length() <= 7) {
            return false;
        }
        String prefix = trimmed.substring(0, 7).toLowerCase(Locale.ROOT);
        if (!"bearer ".equals(prefix)) {
            return false;
        }
        String providedToken = trimmed.substring(7).trim();
        if (providedToken.isEmpty()) {
            return false;
        }
        byte[] expectedBytes = expectedToken.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = providedToken.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, providedBytes);
    }

    private static String readBoundedBody(InputStream input, int maxBytes) throws IOException, BadRequestException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[256];
        int total = 0;
        int read;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BadRequestException("Request body exceeds maximum size of " + maxBytes + " bytes");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isUnavailableTargetError(RemoteException error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof ConnectException
                    || current instanceof ConnectIOException
                    || current instanceof NoSuchObjectException
                    || current instanceof UnknownHostException) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null && (msg.contains("No ESP32 command target registered")
                    || msg.contains("No identified ESP32 client connected")
                    || msg.contains("ESP32 client disconnected")
                    || msg.contains("TcpTelemetryServer is not running")
                    || msg.contains("CollisionAlertServer is not running")
                    || msg.contains("Failed to deliver command"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean applyCorsHeaders(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        List<String> allowed = config.allowedOrigins();
        Headers responseHeaders = exchange.getResponseHeaders();

        if (allowed.contains("*")) {
            responseHeaders.set("Access-Control-Allow-Origin", "*");
            responseHeaders.set("Access-Control-Allow-Methods", "GET, OPTIONS");
            responseHeaders.set("Access-Control-Allow-Headers", "Content-Type");
            return true;
        }

        if (origin == null || origin.isBlank()) {
            return true;
        }

        if (allowed.contains(origin)) {
            responseHeaders.set("Access-Control-Allow-Origin", origin);
            responseHeaders.set("Vary", "Origin");
            responseHeaders.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            responseHeaders.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
            return true;
        }

        return false;
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=UTF-8");
        headers.set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(statusCode, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) throws BadRequestException {
        Map<String, String> params = new HashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                throw new BadRequestException("Malformed query parameter: " + pair);
            }
            String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            params.put(key, value);
        }
        return params;
    }

    private static void validateAllowedParams(Map<String, String> query, Set<String> allowed)
            throws BadRequestException {
        for (String key : query.keySet()) {
            if (!allowed.contains(key)) {
                throw new BadRequestException("Unsupported query parameter: " + key);
            }
        }
    }

    private static int parsePositiveInt(String raw, String name, int defaultValue) throws BadRequestException {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        final int value;
        try {
            value = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new BadRequestException(name + " must be an integer: '" + raw + "'");
        }
        if (value <= 0 || value > MAX_LIMIT) {
            throw new BadRequestException(name + " must be between 1 and " + MAX_LIMIT + ": " + value);
        }
        return value;
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        HttpServer s = this.server;
        if (s != null) {
            s.stop(1);
            this.server = null;
        }

        ExecutorService exec = this.executor;
        if (exec != null) {
            exec.shutdown();
            try {
                exec.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            this.executor = null;
        }

        LOGGER.info("EdgeGuardHttpServer stopped");
    }

    private static final class BadRequestException extends Exception {
        BadRequestException(String message) {
            super(message);
        }
    }
}

