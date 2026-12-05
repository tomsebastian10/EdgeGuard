package com.edgeguard.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable HTTP / REST server configuration for {@link EdgeGuardHttpServer}.
 * Precedence: CLI arguments &gt; environment variables &gt; built-in defaults.
 */
public record WebConfig(
        String bindAddress,
        int port,
        List<String> allowedOrigins,
        String controlToken
) {
    public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
    public static final int DEFAULT_PORT = 8080;
    public static final List<String> DEFAULT_ALLOWED_ORIGINS = List.of(
            "http://localhost:8080",
            "http://127.0.0.1:8080",
            "http://localhost:5500",
            "http://127.0.0.1:5500"
    );

    public static final String ENV_HTTP_BIND = "EDGEGUARD_HTTP_BIND";
    public static final String ENV_HTTP_PORT = "EDGEGUARD_HTTP_PORT";
    public static final String ENV_CORS_ORIGINS = "EDGEGUARD_CORS_ORIGINS";
    public static final String ENV_CONTROL_TOKEN = "EDGEGUARD_CONTROL_TOKEN";

    public WebConfig(String bindAddress, int port, List<String> allowedOrigins) {
        this(bindAddress, port, allowedOrigins, null);
    }

    public WebConfig {
        Objects.requireNonNull(bindAddress, "bindAddress must not be null");
        if (bindAddress.isBlank()) {
            throw new IllegalArgumentException("bindAddress must not be blank");
        }
        bindAddress = bindAddress.trim();

        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535: " + port);
        }

        Objects.requireNonNull(allowedOrigins, "allowedOrigins must not be null");
        List<String> normalized = new ArrayList<>();
        for (String origin : allowedOrigins) {
            if (origin != null && !origin.isBlank()) {
                normalized.add(origin.trim());
            }
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("allowedOrigins must contain at least one origin");
        }
        allowedOrigins = List.copyOf(normalized);

        controlToken = (controlToken != null && !controlToken.isBlank()) ? controlToken.trim() : null;
    }

    @Override
    public String toString() {
        return "WebConfig[bindAddress=" + bindAddress
                + ", port=" + port
                + ", allowedOrigins=" + allowedOrigins
                + ", controlToken=" + (controlToken != null ? "[REDACTED]" : "null")
                + "]";
    }

    public static WebConfig loadPermissive(String[] args) {
        return from(args, System.getenv(), true);
    }

    public static WebConfig from(String[] args, Map<String, String> env) {
        return from(args, env, false);
    }

    public static WebConfig from(String[] args, Map<String, String> env, boolean ignoreUnknownFlags) {
        Objects.requireNonNull(args, "args must not be null");
        Objects.requireNonNull(env, "env must not be null");

        String bindAddress = DEFAULT_BIND_ADDRESS;
        int port = DEFAULT_PORT;
        List<String> origins = DEFAULT_ALLOWED_ORIGINS;
        String controlToken = env.get(ENV_CONTROL_TOKEN);

        String envBind = env.get(ENV_HTTP_BIND);
        if (envBind != null && !envBind.isBlank()) {
            bindAddress = envBind.trim();
        }

        String envPort = env.get(ENV_HTTP_PORT);
        if (envPort != null && !envPort.isBlank()) {
            port = parsePort(envPort, ENV_HTTP_PORT);
        }

        String envOrigins = env.get(ENV_CORS_ORIGINS);
        if (envOrigins != null && !envOrigins.isBlank()) {
            origins = parseOrigins(envOrigins, ENV_CORS_ORIGINS);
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
                case "--http-bind" -> bindAddress = requireNonBlank(value, key);
                case "--http-port" -> port = parsePort(value, key);
                case "--cors-origins" -> origins = parseOrigins(value, key);
                default -> {
                    if (!ignoreUnknownFlags) {
                        throw new IllegalArgumentException("Unknown argument: " + key);
                    }
                }
            }
        }

        return new WebConfig(bindAddress, port, origins, controlToken);
    }

    private static boolean isKnownFlag(String key) {
        return "--http-bind".equals(key) || "--http-port".equals(key) || "--cors-origins".equals(key);
    }

    private static int parsePort(String raw, String source) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port for " + source + ": '" + raw + "'", e);
        }
    }

    private static List<String> parseOrigins(String raw, String source) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(source + " must not be blank");
        }
        String[] parts = raw.split(",");
        List<String> list = new ArrayList<>();
        for (String part : parts) {
            if (!part.isBlank()) {
                list.add(part.trim());
            }
        }
        if (list.isEmpty()) {
            throw new IllegalArgumentException(source + " must contain at least one origin");
        }
        return list;
    }

    private static String requireNonBlank(String value, String source) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(source + " must not be blank");
        }
        return value.trim();
    }
}

