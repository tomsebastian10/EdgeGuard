package com.edgeguard.config;

import com.edgeguard.rmi.CollisionAlertService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RmiConfigTest {

    @Test
    void loadsDefaultValues() {
        RmiConfig config = RmiConfig.from(new String[0], Map.of());
        assertEquals(RmiConfig.DEFAULT_HOST, config.host());
        assertEquals(RmiConfig.DEFAULT_PORT, config.port());
        assertEquals(CollisionAlertService.DEFAULT_SERVICE_NAME, config.serviceName());
    }

    @Test
    void loadsOverridesFromEnvAndCliWithCliPrecedence() {
        Map<String, String> env = Map.of(
                RmiConfig.ENV_RMI_HOST, "10.0.0.5",
                RmiConfig.ENV_RMI_PORT, "2099",
                RmiConfig.ENV_RMI_SERVICE, "EnvService"
        );
        RmiConfig fromEnv = RmiConfig.from(new String[0], env);
        assertEquals("10.0.0.5", fromEnv.host());
        assertEquals(2099, fromEnv.port());
        assertEquals("EnvService", fromEnv.serviceName());

        String[] args = {"--rmi-host=127.0.0.1", "--rmi-port", "3099", "--rmi-service=CliService"};
        RmiConfig fromCli = RmiConfig.from(args, env);
        assertEquals("127.0.0.1", fromCli.host());
        assertEquals(3099, fromCli.port());
        assertEquals("CliService", fromCli.serviceName());
    }

    @Test
    void permissiveModeIgnoresUnrelatedFlags() {
        String[] args = {"--port=5050", "--db-path", "data/test.db", "--rmi-port=1199"};
        RmiConfig config = RmiConfig.from(args, Map.of(), true);
        assertEquals(1199, config.port());
    }

    @Test
    void rejectsInvalidValuesAndUnknownStrictFlags() {
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-port=0"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-port=65536"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-port=abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-host="}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-service="}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--rmi-port"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RmiConfig.from(new String[]{"--unknown=1"}, Map.of()));
    }
}

