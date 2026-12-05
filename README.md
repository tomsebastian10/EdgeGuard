# EdgeGuard

Real-time TinyML vibration and collision alert monitoring system:

`ESP32 + MPU6050 → TinyML (32-sample windows) → Wi-Fi TCP (:5050) → Esp32RmiBridge → Java RMI (:1099) → CollisionAlertServer → SQLite + REST API (:8080)`

- **Firmware**: `firmware/sketch_dec4a/` (ESP32-WROOM + MPU6050 TinyML classifier)
- **Java Backend & Swing UI**: `java-app/` (see [java-app/README.md](java-app/README.md) for Maven, RMI, Swing, and Docker details)
- **Web Dashboard (GitHub Pages)**: `docs/` (`index.html`, `styles.css`, `app.js`)

## Run the Web Dashboard Locally

1. Start the Java backend (either via Docker/Podman or Maven):
   ```bash
   cd java-app
   mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
   EDGEGUARD_CORS_ORIGINS="http://localhost:5500,http://127.0.0.1:5500" \
     java -cp "target/classes:$(cat target/cp.txt)" com.edgeguard.EdgeGuardBackendLauncher
   ```
2. Serve `docs/` locally on port `5500`:
   ```bash
   python3 -m http.server 5500 --directory docs
   ```
3. Open `http://localhost:5500` in your browser. On `localhost`, the dashboard defaults to `http://localhost:8080`.

## GitHub Pages Setup (`docs/`)

The web dashboard is designed to be published at `https://tomsebastian10.github.io/EdgeGuard/`.

1. Push the repository (including `docs/`) to GitHub on `main`.
2. In your GitHub repository, open **Settings → Pages**:
   - **Source**: `Deploy from a branch`
   - **Branch**: `main`
   - **Folder**: `/docs`
   - Click **Save**.

## Configuring the API Base URL

No backend hostname or secret is hardcoded in `docs/`. Configure the API endpoint at runtime using any of these options:

- **Dashboard UI**: Enter your backend URL in the **API Base URL** field and click **Connect** (saved in browser `localStorage`).
- **Query Parameter**: Open `https://tomsebastian10.github.io/EdgeGuard/?api=https://your-backend-domain` (also saved to `localStorage`).

On the Java backend, allow the exact GitHub Pages origin (do **not** use `*` in production):

```bash
EDGEGUARD_CORS_ORIGINS="https://tomsebastian10.github.io"
```

## Why HTTPS Is Required for Public GitHub Pages

GitHub Pages always serves `https://tomsebastian10.github.io/EdgeGuard/` over **HTTPS**. Modern browsers block `fetch()` requests from an `https://` page to a plain `http://` backend due to **mixed-content security restrictions**.

To use the public GitHub Pages dashboard with a live backend, place an HTTPS reverse proxy (e.g., Caddy or Nginx with TLS) or an HTTPS tunnel (e.g., Cloudflare Tunnel) in front of port `8080` on the host running `EdgeGuardBackendLauncher`.
