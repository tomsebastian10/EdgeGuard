package com.edgeguard.web;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WebConfigTest {

    @Test
    void loadsLocalhostDefaultsWithoutUnrestrictedWildcardCors() {
        WebConfig config = WebConfig.from(new String[0], Map.of());

        assertEquals(WebConfig.DEFAULT_BIND_ADDRESS, config.bindAddress());
        assertEquals(WebConfig.DEFAULT_PORT, config.port());
        assertFalse(config.allowedOrigins().contains("*"));
        assertTrue(config.allowedOrigins().contains("http://localhost:8080"));
    }

    @Test
    void loadsEnvAndCliOverridesWithCliPrecedence() {
        Map<String, String> env = Map.of(
                WebConfig.ENV_HTTP_BIND, "127.0.0.1",
                WebConfig.ENV_HTTP_PORT, "9090",
                WebConfig.ENV_CORS_ORIGINS, "http://localhost:3000,http://127.0.0.1:3000"
        );

        WebConfig fromEnv = WebConfig.from(new String[0], env);
        assertEquals("127.0.0.1", fromEnv.bindAddress());
        assertEquals(9090, fromEnv.port());
        assertEquals(List.of("http://localhost:3000", "http://127.0.0.1:3000"), fromEnv.allowedOrigins());

        WebConfig fromCli = WebConfig.from(
                new String[]{"--http-bind=0.0.0.0", "--http-port", "8085", "--cors-origins=https://example.github.io"},
                env);
        assertEquals("0.0.0.0", fromCli.bindAddress());
        assertEquals(8085, fromCli.port());
        assertEquals(List.of("https://example.github.io"), fromCli.allowedOrigins());
    }

    @Test
    void rejectsInvalidPortsOriginsAndFlags() {
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--http-port=-1"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--http-port=65536"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--http-port=abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--cors-origins= , "}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--http-bind="}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> WebConfig.from(new String[]{"--unknown=1"}, Map.of()));
    }

    @Test
    void loadsControlTokenFromEnvAndRedactsToString() {
        String sampleValue = "ephemeral-unit-test-value";
        WebConfig withToken = WebConfig.from(
                new String[0],
                Map.of(WebConfig.ENV_CONTROL_TOKEN, "  " + sampleValue + "  "));
        assertEquals(sampleValue, withToken.controlToken());
        assertFalse(withToken.toString().contains(sampleValue));
        assertTrue(withToken.toString().contains("[REDACTED]"));

        WebConfig blankToken = WebConfig.from(
                new String[0],
                Map.of(WebConfig.ENV_CONTROL_TOKEN, "   "));
        assertNull(blankToken.controlToken());
    }
}

