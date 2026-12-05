package com.edgeguard.config;

import com.edgeguard.ingest.TcpTelemetryServer;
import com.edgeguard.persistence.SqliteConnectionProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AppConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsDefaultsWhenNoArgsOrEnvProvided() {
        AppConfig config = AppConfig.from(new String[0], Map.of());

        assertEquals(TcpTelemetryServer.DEFAULT_BIND_ADDRESS, config.bindAddress());
        assertEquals(TcpTelemetryServer.DEFAULT_PORT, config.port());
        assertEquals(
                SqliteConnectionProvider.resolveDefaultDatabasePath().toAbsolutePath().normalize(),
                config.databasePath());
    }

    @Test
    void loadsOverridesFromEnvironmentVariables() {
        Path customDb = tempDir.resolve("env/edgeguard.db");
        Map<String, String> env = Map.of(
                AppConfig.ENV_BIND_ADDRESS, "127.0.0.1",
                AppConfig.ENV_PORT, "6060",
                AppConfig.ENV_DB_PATH, customDb.toString()
        );

        AppConfig config = AppConfig.from(new String[0], env);

        assertEquals("127.0.0.1", config.bindAddress());
        assertEquals(6060, config.port());
        assertEquals(customDb.toAbsolutePath().normalize(), config.databasePath());
    }

    @Test
    void cliArgumentsOverrideEnvironmentVariables() {
        Path envDb = tempDir.resolve("env.db");
        Path cliDb = tempDir.resolve("cli.db");
        Map<String, String> env = Map.of(
                AppConfig.ENV_BIND_ADDRESS, "127.0.0.1",
                AppConfig.ENV_PORT, "6060",
                AppConfig.ENV_DB_PATH, envDb.toString()
        );
        String[] args = {
                "--bind=0.0.0.0",
                "--port", "7070",
                "--db-path=" + cliDb
        };

        AppConfig config = AppConfig.from(args, env);

        assertEquals("0.0.0.0", config.bindAddress());
        assertEquals(7070, config.port());
        assertEquals(cliDb.toAbsolutePath().normalize(), config.databasePath());
    }

    @Test
    void supportsSpaceAndEqualsCliForms() {
        Path db1 = tempDir.resolve("one.db");
        Path db2 = tempDir.resolve("two.db");

        AppConfig c1 = AppConfig.from(
                new String[]{"--bind-address", "127.0.0.1", "--port=5555", "--db", db1.toString()},
                Map.of());
        assertEquals("127.0.0.1", c1.bindAddress());
        assertEquals(5555, c1.port());
        assertEquals(db1.toAbsolutePath().normalize(), c1.databasePath());

        AppConfig c2 = AppConfig.from(
                new String[]{"--bind=0.0.0.0", "--port", "0", "--db-path", db2.toString()},
                Map.of());
        assertEquals("0.0.0.0", c2.bindAddress());
        assertEquals(0, c2.port());
        assertEquals(db2.toAbsolutePath().normalize(), c2.databasePath());
    }

    @Test
    void rejectsInvalidPortAndArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--port=-1"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--port=65536"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--port=abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[0], Map.of(AppConfig.ENV_PORT, "not-a-number")));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--port"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--unknown=1"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--bind="}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.from(new String[]{"--db="}, Map.of()));
    }
}

