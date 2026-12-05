package com.edgeguard.config;

import com.edgeguard.rmi.CollisionAlertService;

import java.util.Map;
import java.util.Objects;

/**
 * Immutable Java RMI configuration for {@code CollisionAlertServer},
 * {@code Esp32RmiBridge}, and {@code EdgeGuardDashboard}.
 * Precedence: CLI arguments &gt; environment variables &gt; built-in defaults.
 */
public record RmiConfig(
        String host,
        int port,
        String serviceName
) {
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 1099;

    public static final String ENV_RMI_HOST = "EDGEGUARD_RMI_HOST";
    public static final String ENV_RMI_PORT = "EDGEGUARD_RMI_PORT";
    public static final String ENV_RMI_SERVICE = "EDGEGUARD_RMI_SERVICE";

    public RmiConfig {
        Objects.requireNonNull(host, "host must not be null");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        host = host.trim();

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535: " + port);
        }

        Objects.requireNonNull(serviceName, "serviceName must not be null");
        if (serviceName.isBlank()) {
            throw new IllegalArgumentException("serviceName must not be blank");
        }
        serviceName = serviceName.trim();
    }

    public static RmiConfig load(String[] args) {
        return from(args, System.getenv(), false);
    }

    public static RmiConfig loadPermissive(String[] args) {
        return from(args, System.getenv(), true);
    }

    public static RmiConfig from(String[] args, Map<String, String> env) {
        return from(args, env, false);
    }

    public static RmiConfig from(String[] args, Map<String, String> env, boolean ignoreUnknownFlags) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(env, "env must not be null");

        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        String serviceName = CollisionAlertService.DEFAULT_SERVICE_NAME;

        String envHost = env.get(ENV_RMI_HOST);
        if (envHost != null && !envHost.isBlank()) {
            host = envHost.trim();
        }

        String envPort = env.get(ENV_RMI_PORT);
        if (envPort != null && !envPort.isBlank()) {
            port = parsePort(envPort, ENV_RMI_PORT);
        }

        String envService = env.get(ENV_RMI_SERVICE);
        if (envService != null && !envService.isBlank()) {
            serviceName = envService.trim();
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
                if (!isKnownFlag(key)) {
                    if (ignoreUnknownFlags) {
                        continue;
                    }
                    throw new IllegalArgumentException("Unknown argument: " + key);
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for argument: " + key);
                }
                value = args[++i];
            }

            switch (key) {
                case "--rmi-host" -> host = requireNonBlank(value, key);
                case "--rmi-port" -> port = parsePort(value, key);
                case "--rmi-service" -> serviceName = requireNonBlank(value, key);
                default -> {
                    if (!ignoreUnknownFlags) {
                        throw new IllegalArgumentException("Unknown argument: " + key);
                    }
                }
            }
        }

        return new RmiConfig(host, port, serviceName);
    }

    private static boolean isKnownFlag(String key) {
        return "--rmi-host".equals(key) || "--rmi-port".equals(key) || "--rmi-service".equals(key);
    }

    private static int parsePort(String raw, String source) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port for " + source + ": '" + raw + "'", e);
        }
    }

    private static String requireNonBlank(String value, String source) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(source + " must not be blank");
        }
        return value.trim();
    }
}

