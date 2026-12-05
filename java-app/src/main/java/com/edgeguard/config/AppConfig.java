package com.edgeguard.config;

import com.edgeguard.ingest.TcpTelemetryServer;
import com.edgeguard.persistence.SqliteConnectionProvider;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable runtime configuration for {@code EdgeGuardApplication}.
 * Precedence: CLI arguments &gt; environment variables &gt; built-in defaults.
 */
public record AppConfig(
        String bindAddress,
        int port,
        Path databasePath
) {
    public static final String ENV_PORT = "EDGEGUARD_PORT";
    public static final String ENV_DB_PATH = "EDGEGUARD_DB_PATH";
    public static final String ENV_BIND_ADDRESS = "EDGEGUARD_BIND_ADDRESS";

    public AppConfig {
        Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        if (bindAddress.isBlank()) {
            throw new IllegalArgumentException("bindAddress must not be blank");
        }
        bindAddress = bindAddress.trim();
        try {
            InetAddress.getByName(bindAddress);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Invalid bindAddress: '" + bindAddress + "'", e);
        }

        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535: " + port);
        }

        Objects.requireNonNull(databasePath, "databasePath must not be null");
        if (databasePath.toString().isBlank()) {
            throw new IllegalArgumentException("databasePath must not be blank");
        }
        databasePath = databasePath.toAbsolutePath().normalize();
    }

    /**
     * Loads configuration from command-line arguments and {@link System#getenv()}.
     */
    public static AppConfig load(String[] args) {
        return from(args, System.getenv());
    }

    /**
     * Parses configuration from explicit CLI arguments and environment map.
     */
    public static AppConfig from(String[] args, Map<String, String> env) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(env, "env must not be null");

        String bindAddress = TcpTelemetryServer.DEFAULT_BIND_ADDRESS;
        int port = TcpTelemetryServer.DEFAULT_PORT;
        Path databasePath = SqliteConnectionProvider.resolveDefaultDatabasePath();

        String envBind = env.get(ENV_BIND_ADDRESS);
        if (envBind != null && !envBind.isBlank()) {
            bindAddress = envBind.trim();
        }

        String envPort = env.get(ENV_PORT);
        if (envPort != null && !envPort.isBlank()) {
            port = parsePort(envPort, ENV_PORT);
        }

        String envDb = env.get(ENV_DB_PATH);
        if (envDb != null && !envDb.isBlank()) {
            databasePath = parsePath(envDb, ENV_DB_PATH);
        }

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null || arg.isBlank()) {
                continue;
            }

            String key;
            String value;
            int eqIdx = arg.indexOf('=');
            if (eqIdx >= 0) {
                key = arg.substring(0, eqIdx);
                value = arg.substring(eqIdx + 1);
            } else {
                key = arg;
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for argument: " + key);
                }
                value = args[++i];
            }

            switch (key) {
                case "--port" -> port = parsePort(value, "--port");
                case "--db", "--db-path" -> databasePath = parsePath(value, key);
                case "--bind", "--bind-address" -> {
                    if (value.isBlank()) {
                        throw new IllegalArgumentException(key + " must not be blank");
                    }
                    bindAddress = value.trim();
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + key);
            }
        }

        return new AppConfig(bindAddress, port, databasePath);
    }

    private static int parsePort(String raw, String source) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port for " + source + ": '" + raw + "'", e);
        }
    }

    private static Path parsePath(String raw, String source) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(source + " must not be blank");
        }
        return Path.of(raw.trim());
    }
}

