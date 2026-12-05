package com.edgeguard.ingest;

import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * TCP server that accepts ESP32 telemetry connections over {@link ServerSocket},
 * parses newline-delimited CSV frames via {@link TelemetryParser}, and dispatches
 * valid {@link TelemetryPacket}s to a {@link TelemetryListener}.
 */
public final class TcpTelemetryServer implements AutoCloseable {

    public static final int DEFAULT_PORT = 5050;
    public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
    public static final int DEFAULT_MAX_CLIENTS = 16;
    public static final int DEFAULT_SOCKET_READ_TIMEOUT_MS = 30_000;
    public static final int MAX_LINE_LENGTH = 256;

    private static final int ACCEPT_BACKLOG = 50;
    private static final int OVERSIZED_DRAIN_LIMIT = 4096;
    private static final Logger LOGGER = Logger.getLogger(TcpTelemetryServer.class.getName());

    private final String bindAddress;
    private final int configuredPort;
    private final TelemetryParser parser;
    private final TelemetryListener listener;
    private final Consumer<MotorProtectionStatus> statusListener;
    private final int maxClients;
    private final int socketReadTimeoutMs;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Set<Socket> activeClients = ConcurrentHashMap.newKeySet();
    private final Object clientGate = new Object();

    private volatile ServerSocket serverSocket;
    private volatile ExecutorService clientExecutor;
    private volatile Thread acceptThread;

    public TcpTelemetryServer(TelemetryParser parser, TelemetryListener listener) {
        this(DEFAULT_BIND_ADDRESS, DEFAULT_PORT, parser, listener);
    }

    public TcpTelemetryServer(int port, TelemetryParser parser, TelemetryListener listener) {
        this(DEFAULT_BIND_ADDRESS, port, parser, listener);
    }

    public TcpTelemetryServer(
            String bindAddress, int port, TelemetryParser parser, TelemetryListener listener) {
        this(bindAddress, port, parser, listener, DEFAULT_MAX_CLIENTS, DEFAULT_SOCKET_READ_TIMEOUT_MS);
    }

    public TcpTelemetryServer(
            String bindAddress,
            int port,
            TelemetryParser parser,
            TelemetryListener listener,
            int maxClients,
            int socketReadTimeoutMs) {
        this(bindAddress, port, parser, listener, status -> {}, maxClients, socketReadTimeoutMs);
    }

    public TcpTelemetryServer(
            String bindAddress,
            int port,
            TelemetryParser parser,
            TelemetryListener listener,
            Consumer<MotorProtectionStatus> statusListener) {
        this(bindAddress, port, parser, listener, statusListener,
                DEFAULT_MAX_CLIENTS, DEFAULT_SOCKET_READ_TIMEOUT_MS);
    }

    public TcpTelemetryServer(
            String bindAddress,
            int port,
            TelemetryParser parser,
            TelemetryListener listener,
            Consumer<MotorProtectionStatus> statusListener,
            int maxClients,
            int socketReadTimeoutMs) {
        Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        if (bindAddress.isBlank()) {
            throw new IllegalArgumentException("bindAddress must not be blank");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535: " + port);
        }
        if (maxClients <= 0) {
            throw new IllegalArgumentException("maxClients must be positive: " + maxClients);
        }
        if (socketReadTimeoutMs <= 0) {
            throw new IllegalArgumentException("socketReadTimeoutMs must be positive: " + socketReadTimeoutMs);
        }
        this.bindAddress = bindAddress.trim();
        this.configuredPort = port;
        this.parser = Objects.requireNonNull(parser, "parser must not be null");
        this.listener = Objects.requireNonNull(listener, "listener must not be null");
        this.statusListener = Objects.requireNonNull(statusListener, "statusListener must not be null");
        this.maxClients = maxClients;
        this.socketReadTimeoutMs = socketReadTimeoutMs;
    }

    /**
     * Binds the {@link ServerSocket} and starts accepting client connections asynchronously.
     */
    public synchronized void start() throws IOException {
        if (running.get()) {
            throw new IllegalStateException("TcpTelemetryServer is already running");
        }

        InetAddress inetAddress = InetAddress.getByName(bindAddress);
        ServerSocket boundSocket = new ServerSocket(configuredPort, ACCEPT_BACKLOG, inetAddress);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

        this.serverSocket = boundSocket;
        this.clientExecutor = executor;
        this.running.set(true);

        Thread thread = Thread.ofVirtual()
                .name("edgeguard-tcp-accept-" + boundSocket.getLocalPort())
                .start(this::acceptLoop);
        this.acceptThread = thread;

        LOGGER.log(Level.INFO, "EdgeGuard TCP server listening on {0}:{1}",
                new Object[]{bindAddress, String.valueOf(boundSocket.getLocalPort())});
    }

    public String getBindAddress() {
        return bindAddress;
    }

    /**
     * Returns the bound local TCP port, or {@code -1} if the server is not bound.
     */
    public int getLocalPort() {
        ServerSocket socket = this.serverSocket;
        return socket != null ? socket.getLocalPort() : -1;
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getActiveClientCount() {
        return activeClients.size();
    }

    public int getMaxClients() {
        return maxClients;
    }

    private void acceptLoop() {
        ServerSocket socket = this.serverSocket;
        while (running.get() && socket != null && !socket.isClosed()) {
            try {
                Socket clientSocket = socket.accept();
                if (!running.get()) {
                    closeQuietly(clientSocket);
                    break;
                }
                boolean accepted;
                synchronized (clientGate) {
                    if (activeClients.size() >= maxClients) {
                        accepted = false;
                    } else {
                        activeClients.add(clientSocket);
                        accepted = true;
                    }
                }
                if (!accepted) {
                    LOGGER.log(Level.WARNING,
                            "Rejecting TCP client {0}: max concurrent clients ({1}) reached",
                            new Object[]{String.valueOf(clientSocket.getRemoteSocketAddress()), String.valueOf(maxClients)});
                    closeQuietly(clientSocket);
                    continue;
                }
                clientExecutor.execute(() -> handleClient(clientSocket));
            } catch (SocketException e) {
                if (running.get()) {
                    LOGGER.log(Level.WARNING, "Socket error in accept loop", e);
                }
            } catch (IOException e) {
                if (running.get()) {
                    LOGGER.log(Level.WARNING, "I/O error accepting client connection", e);
                }
            }
        }
    }

    private void handleClient(Socket clientSocket) {
        String remoteAddress = String.valueOf(clientSocket.getRemoteSocketAddress());
        LOGGER.log(Level.FINE, "Client connected: {0}", remoteAddress);
        try (clientSocket;
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))) {
            clientSocket.setSoTimeout(socketReadTimeoutMs);
            while (running.get()) {
                LineReadResult result = readBoundedLine(reader);
                if (result.status() == LineStatus.EOF) {
                    break;
                }
                if (result.status() == LineStatus.INCOMPLETE) {
                    LOGGER.log(Level.WARNING, "Incomplete telemetry line (missing newline) from {0}; closing",
                            remoteAddress);
                    break;
                }
                if (result.status() == LineStatus.OVERSIZED) {
                    LOGGER.log(Level.WARNING, "Oversized telemetry line (> {0} chars) from {1}; rejected",
                            new Object[]{String.valueOf(MAX_LINE_LENGTH), remoteAddress});
                    continue;
                }
                if (result.status() == LineStatus.UNTERMINATED_FLOOD) {
                    LOGGER.log(Level.WARNING, "Unterminated oversized stream from {0}; closing connection",
                            remoteAddress);
                    break;
                }
                String line = result.line();
                if (line.isBlank()) {
                    continue;
                }
                processLine(line, remoteAddress);
            }
        } catch (SocketTimeoutException e) {
            if (running.get()) {
                LOGGER.log(Level.WARNING, "Client {0} read timed out after {1} ms; closing connection",
                        new Object[]{remoteAddress, String.valueOf(socketReadTimeoutMs)});
            }
        } catch (IOException e) {
            if (running.get()) {
                LOGGER.log(Level.FINE, "Client connection closed/errored ({0}): {1}",
                        new Object[]{remoteAddress, e.getMessage()});
            }
        } finally {
            synchronized (clientGate) {
                activeClients.remove(clientSocket);
            }
            LOGGER.log(Level.FINE, "Client disconnected: {0}", remoteAddress);
        }
    }

    private static LineReadResult readBoundedLine(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder(96);
        while (true) {
            int ch = reader.read();
            if (ch == -1) {
                if (sb.length() == 0) {
                    return LineReadResult.eof();
                }
                return LineReadResult.incomplete();
            }
            if (ch == '\n') {
                return LineReadResult.ok(sb.toString());
            }
            if (sb.length() >= MAX_LINE_LENGTH) {
                int drained = 0;
                while (drained < OVERSIZED_DRAIN_LIMIT) {
                    int next = reader.read();
                    if (next == -1) {
                        return LineReadResult.eof();
                    }
                    if (next == '\n') {
                        return LineReadResult.oversized();
                    }
                    drained++;
                }
                return LineReadResult.unterminatedFlood();
            }
            sb.append((char) ch);
        }
    }

    private enum LineStatus {
        OK, EOF, INCOMPLETE, OVERSIZED, UNTERMINATED_FLOOD
    }

    private record LineReadResult(LineStatus status, String line) {
        static LineReadResult ok(String line) {
            return new LineReadResult(LineStatus.OK, line);
        }

        static LineReadResult eof() {
            return new LineReadResult(LineStatus.EOF, null);
        }

        static LineReadResult incomplete() {
            return new LineReadResult(LineStatus.INCOMPLETE, null);
        }

        static LineReadResult oversized() {
            return new LineReadResult(LineStatus.OVERSIZED, null);
        }

        static LineReadResult unterminatedFlood() {
            return new LineReadResult(LineStatus.UNTERMINATED_FLOOD, null);
        }
    }

    private void processLine(String line, String remoteAddress) {
        if (parser instanceof CsvTelemetryParser csvParser && csvParser.isStatusFrame(line)) {
            final MotorProtectionStatus status;
            try {
                status = csvParser.parseStatusFrame(line);
            } catch (TelemetryParseException e) {
                LOGGER.log(Level.WARNING, "Malformed STATUS frame from {0}: {1}",
                        new Object[]{remoteAddress, e.getMessage()});
                return;
            }
            try {
                statusListener.accept(status);
            } catch (RuntimeException e) {
                LOGGER.log(Level.SEVERE, "Status listener failed for frame from " + remoteAddress, e);
            }
            return;
        }

        final TelemetryPacket packet;
        try {
            packet = parser.parse(line);
        } catch (TelemetryParseException e) {
            LOGGER.log(Level.WARNING, "Malformed telemetry from {0}: {1}",
                    new Object[]{remoteAddress, e.getMessage()});
            return;
        }

        try {
            listener.onTelemetry(packet);
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Telemetry listener failed for packet from " + remoteAddress, e);
        }
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        closeQuietly(serverSocket);
        for (Socket client : activeClients) {
            closeQuietly(client);
        }
        activeClients.clear();

        ExecutorService executor = this.clientExecutor;
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        Thread thread = this.acceptThread;
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        LOGGER.info("EdgeGuard TCP server stopped");
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best-effort cleanup during shutdown.
            }
        }
    }
}

