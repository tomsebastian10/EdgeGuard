package com.edgeguard.ingest;

import com.edgeguard.model.CommandAck;
import com.edgeguard.model.MotorCommand;
import com.edgeguard.model.MotorProtectionStatus;
import com.edgeguard.model.TelemetryPacket;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    private final AtomicLong identificationSeq = new AtomicLong(0L);
    private final Map<Socket, ClientSession> activeClients = new ConcurrentHashMap<>();
    private final Map<Long, PendingAck> pendingAcks = new ConcurrentHashMap<>();
    private final Object clientGate = new Object();

    private volatile ClientSession latestSession;
    private volatile ServerSocket serverSocket;
    private volatile ExecutorService clientExecutor;
    private volatile Thread acceptThread;

    private record PendingAck(ClientSession session, CompletableFuture<CommandAck> future) {
    }

    private static final class ClientSession {
        final Socket socket;
        final Object writeLock = new Object();
        volatile boolean identified;
        volatile long identifiedOrder;

        ClientSession(Socket socket) {
            this.socket = socket;
        }
    }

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

    public int getPendingCommandCount() {
        return pendingAcks.size();
    }

    /**
     * Sends a {@link MotorCommand} to the active ESP32 client over TCP and waits for the
     * sequence-correlated {@link CommandAck}.
     */
    public CommandAck sendCommand(MotorCommand command, Duration timeout)
            throws IOException, TimeoutException {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        if (!running.get()) {
            throw new IOException("TcpTelemetryServer is not running");
        }

        ClientSession session;
        synchronized (clientGate) {
            session = this.latestSession;
            if (session == null || !session.identified || session.socket.isClosed()) {
                session = selectMostRecentIdentifiedSession();
                this.latestSession = session;
            }
        }
        if (session == null || !session.identified || session.socket.isClosed()) {
            throw new IOException("No identified ESP32 client connected");
        }

        CompletableFuture<CommandAck> future = new CompletableFuture<>();
        PendingAck pending = new PendingAck(session, future);
        if (pendingAcks.putIfAbsent(command.seq(), pending) != null) {
            throw new IllegalStateException("Duplicate pending command seq: " + command.seq());
        }

        try {
            byte[] bytes = command.toWireLine().getBytes(StandardCharsets.UTF_8);
            synchronized (session.writeLock) {
                if (session.socket.isClosed() || activeClients.get(session.socket) != session) {
                    throw new IOException("ESP32 client disconnected");
                }
                OutputStream out = session.socket.getOutputStream();
                out.write(bytes);
                out.flush();
            }
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            closeQuietly(session.socket);
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for command ACK seq=" + command.seq(), e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException("Command ACK failed for seq=" + command.seq(), cause);
        } finally {
            pendingAcks.remove(command.seq(), pending);
        }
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
                ClientSession acceptedSession = null;
                synchronized (clientGate) {
                    if (activeClients.size() < maxClients) {
                        ClientSession session = new ClientSession(clientSocket);
                        activeClients.put(clientSocket, session);
                        acceptedSession = session;
                    }
                }
                if (acceptedSession == null) {
                    LOGGER.log(Level.WARNING,
                            "Rejecting TCP client {0}: max concurrent clients ({1}) reached",
                            new Object[]{String.valueOf(clientSocket.getRemoteSocketAddress()), String.valueOf(maxClients)});
                    closeQuietly(clientSocket);
                    continue;
                }
                final ClientSession clientSession = acceptedSession;
                clientExecutor.execute(() -> handleClient(clientSocket, clientSession));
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

    private void handleClient(Socket clientSocket, ClientSession session) {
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
                processLine(session, line, remoteAddress);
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
                ClientSession removed = activeClients.remove(clientSocket);
                if (removed != null && removed == latestSession) {
                    latestSession = selectMostRecentIdentifiedSession();
                }
            }
            failPendingAcksForSession(session, "ESP32 client disconnected");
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

    private void processLine(ClientSession session, String line, String remoteAddress) {
        if (parser instanceof CsvTelemetryParser csvParser && csvParser.isAckFrame(line)) {
            final CommandAck ack;
            try {
                ack = csvParser.parseAckFrame(line);
            } catch (TelemetryParseException e) {
                LOGGER.log(Level.WARNING, "Malformed ACK frame from {0}: {1}",
                        new Object[]{remoteAddress, e.getMessage()});
                return;
            }
            PendingAck pending = pendingAcks.get(ack.seq());
            if (pending == null) {
                LOGGER.log(Level.FINE, "Received unmatched/late ACK seq={0} from {1}",
                        new Object[]{String.valueOf(ack.seq()), remoteAddress});
                return;
            }
            if (pending.session() != session) {
                LOGGER.log(Level.WARNING,
                        "Ignoring cross-client ACK seq={0} from {1}; expected originating ESP32 session {2}",
                        new Object[]{
                                String.valueOf(ack.seq()),
                                remoteAddress,
                                String.valueOf(pending.session().socket.getRemoteSocketAddress())
                        });
                return;
            }
            if (pendingAcks.remove(ack.seq(), pending)) {
                pending.future().complete(ack);
            }
            return;
        }

        if (parser instanceof CsvTelemetryParser csvParser && csvParser.isStatusFrame(line)) {
            final MotorProtectionStatus status;
            try {
                status = csvParser.parseStatusFrame(line);
            } catch (TelemetryParseException e) {
                LOGGER.log(Level.WARNING, "Malformed STATUS frame from {0}: {1}",
                        new Object[]{remoteAddress, e.getMessage()});
                return;
            }
            markSessionIdentified(session);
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

        markSessionIdentified(session);
        try {
            listener.onTelemetry(packet);
        } catch (RuntimeException e) {
            LOGGER.log(Level.SEVERE, "Telemetry listener failed for packet from " + remoteAddress, e);
        }
    }

    private void markSessionIdentified(ClientSession session) {
        synchronized (clientGate) {
            if (activeClients.get(session.socket) == session && !session.socket.isClosed()) {
                session.identified = true;
                session.identifiedOrder = identificationSeq.incrementAndGet();
                this.latestSession = session;
            }
        }
    }

    private ClientSession selectMostRecentIdentifiedSession() {
        ClientSession best = null;
        for (ClientSession candidate : activeClients.values()) {
            if (candidate.identified && !candidate.socket.isClosed()
                    && (best == null || candidate.identifiedOrder > best.identifiedOrder)) {
                best = candidate;
            }
        }
        return best;
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        closeQuietly(serverSocket);
        synchronized (clientGate) {
            for (Socket client : activeClients.keySet()) {
                closeQuietly(client);
            }
            activeClients.clear();
            latestSession = null;
        }
        failAllPendingAcks("TcpTelemetryServer stopped");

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

    private void failPendingAcksForSession(ClientSession session, String reason) {
        IOException error = new IOException(reason);
        for (Map.Entry<Long, PendingAck> entry : pendingAcks.entrySet()) {
            PendingAck pending = entry.getValue();
            if (pending.session() == session && pendingAcks.remove(entry.getKey(), pending)) {
                pending.future().completeExceptionally(error);
            }
        }
    }

    private void failAllPendingAcks(String reason) {
        IOException error = new IOException(reason);
        for (Map.Entry<Long, PendingAck> entry : pendingAcks.entrySet()) {
            PendingAck pending = entry.getValue();
            if (pendingAcks.remove(entry.getKey(), pending)) {
                pending.future().completeExceptionally(error);
            }
        }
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

