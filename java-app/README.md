# EdgeGuard Java Application

TCP telemetry server, in-memory analytics engine, and SQLite persistence service for EdgeGuard.

## Prerequisites

- **Java 25** (`java -version`)
- **Apache Maven 3.9+** (`mvn -version`)

## Build and Test

From `java-app/`:

```bash
mvn test
mvn package
```

## Run the Application (Standalone Single-Process)

From `java-app/`:

```bash
mvn -q dependency:build-classpath -Dmdep.outputFile=target/cp.txt
java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.EdgeGuardApplication
```

You can pass configuration flags directly at the end of the `java` command (e.g., `--port=5050`).

## Run the Distributed RMI Architecture (3 Independent Processes)

Build the classpath once from `java-app/`:

```bash
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
```

1. **Terminal 1 — `CollisionAlertServer`** (RMI registry + analytics + SQLite persistence):
   ```bash
   java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.rmi.CollisionAlertServer \
     --rmi-port=1099 \
     --db-path=data/edgeguard.db
   ```
2. **Terminal 2 — `Esp32RmiBridge`** (TCP listener for ESP32 → RMI forwarder):
   ```bash
   java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.rmi.Esp32RmiBridge \
     --bind=0.0.0.0 \
     --port=5050 \
     --rmi-host=127.0.0.1 \
     --rmi-port=1099
   ```
3. **Terminal 3 — `EdgeGuardDashboard`** (Java Swing live monitor):
   ```bash
   java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.ui.EdgeGuardDashboard \
     --rmi-host=127.0.0.1 \
     --rmi-port=1099 \
     --refresh-ms=1000
   ```

## Configuration

CLI arguments override environment variables, which override defaults.

| Setting | Default | Environment Variable | CLI Flags |
| --- | --- | --- | --- |
| Bind address | `0.0.0.0` | `EDGEGUARD_BIND_ADDRESS` | `--bind=<addr>`, `--bind-address=<addr>` |
| TCP port | `5050` | `EDGEGUARD_PORT` | `--port=<port>` |
| SQLite DB path | `java-app/data/edgeguard.db` | `EDGEGUARD_DB_PATH` | `--db=<path>`, `--db-path=<path>` |
| RMI host | `127.0.0.1` | `EDGEGUARD_RMI_HOST` | `--rmi-host=<host>` |
| RMI port | `1099` | `EDGEGUARD_RMI_PORT` | `--rmi-port=<port>` |
| RMI service name | `EdgeGuardCollisionAlertService` | `EDGEGUARD_RMI_SERVICE` | `--rmi-service=<name>` |
| HTTP bind address | `0.0.0.0` | `EDGEGUARD_HTTP_BIND` | `--http-bind=<addr>` |
| HTTP REST port | `8080` | `EDGEGUARD_HTTP_PORT` | `--http-port=<port>` |
| CORS origins | localhost dev origins | `EDGEGUARD_CORS_ORIGINS` | `--cors-origins=<csv>` |
| Dashboard refresh | `1000` ms | `EDGEGUARD_REFRESH_MS` | `--refresh-ms=<ms>` |

## Run with Docker Compose

From the project root (`EdgeGuard/`):

```bash
docker compose up --build -d
```

- Exposes HTTP REST API on port `8080` (`GET /api/health`, `/api/live`, `/api/readings`, `/api/events/top`, `/api/counts`) and ESP32 TCP telemetry on port `5050`.
- Runs `com.edgeguard.EdgeGuardBackendLauncher` (`CollisionAlertServer` + `Esp32RmiBridge` with internal loopback RMI on `127.0.0.1:1099`; Swing UI does not run in the container).
- Persists SQLite data at `/app/data/edgeguard.db` using the named Docker volume `edgeguard-data`, surviving container restarts (`docker compose restart` or `docker compose down && docker compose up -d`).
- Override allowed CORS origins without editing files via `EDGEGUARD_CORS_ORIGINS=https://tomsebastian10.github.io docker compose up -d`.

Example with custom port and database path:

```bash
java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.EdgeGuardApplication \
  --bind=0.0.0.0 \
  --port=5050 \
  --db-path=data/edgeguard.db
```

## Stop the Server

Press `Ctrl+C` (or send `SIGTERM`) to trigger the JVM shutdown hook, which closes the `ServerSocket`, disconnects active client handlers, and exits cleanly.

## Finding Your Machine's LAN IP (for ESP32)

On Fedora / Linux, run:

```bash
hostname -I
```

or inspect your Wi-Fi interface address with:

```bash
ip -4 addr show
```

Use the resulting LAN IPv4 address (e.g., `192.168.1.x`) and port `5050` in your ESP32 TCP client configuration.

