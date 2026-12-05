(() => {
  const REFRESH_INTERVAL_MS = 1500;
  const REQUEST_TIMEOUT_MS = 3000;
  const COMMAND_TIMEOUT_MS = 3500;
  const DEFAULT_STALE_THRESHOLD_MS = 5000;
  const STORAGE_KEY = "edgeguard_api_base";
  const TOKEN_STORAGE_KEY = "edgeguard_control_token";
  const VALID_MOTOR_STATUSES = new Set(["RUNNING", "OFF"]);
  const VALID_PROTECTION_STATES = new Set(["NORMAL", "WARNING", "ABNORMAL", "SENSOR_FAULT"]);

  const elements = {
    backendPill: document.getElementById("backend-status-pill"),
    backendText: document.getElementById("backend-status-text"),
    esp32Pill: document.getElementById("esp32-status-pill"),
    esp32Text: document.getElementById("esp32-status-text"),
    configForm: document.getElementById("api-config-form"),
    apiInput: document.getElementById("api-base-input"),
    refreshBtn: document.getElementById("refresh-now-btn"),
    configNotice: document.getElementById("config-notice"),
    classCard: document.getElementById("classification-card"),
    latestClass: document.getElementById("latest-class"),
    latestEventTime: document.getElementById("latest-event-time"),
    latestSeverity: document.getElementById("latest-severity"),
    latestAccStd: document.getElementById("latest-acc-std"),
    latestGyroStd: document.getElementById("latest-gyro-std"),
    motorSection: document.getElementById("motor-protection-section"),
    motorNote: document.getElementById("motor-telemetry-note"),
    motorStatusTile: document.getElementById("motor-status-tile"),
    motorStatusValue: document.getElementById("motor-status-value"),
    protectionStateTile: document.getElementById("protection-state-tile"),
    protectionStateValue: document.getElementById("protection-state-value"),
    motorPwmTile: document.getElementById("motor-pwm-tile"),
    motorPwmValue: document.getElementById("motor-pwm-value"),
    motorLatchTile: document.getElementById("motor-latch-tile"),
    motorLatchValue: document.getElementById("motor-latch-value"),
    tokenForm: document.getElementById("token-form"),
    controlTokenInput: document.getElementById("control-token-input"),
    clearTokenBtn: document.getElementById("clear-token-btn"),
    motorPwmSlider: document.getElementById("motor-pwm-slider"),
    motorPwmTarget: document.getElementById("motor-pwm-target"),
    motorSetPwmBtn: document.getElementById("motor-set-pwm-btn"),
    motorStartBtn: document.getElementById("motor-start-btn"),
    motorStopBtn: document.getElementById("motor-stop-btn"),
    motorCommandFeedback: document.getElementById("motor-command-feedback"),
    countBaseline: document.getElementById("count-baseline"),
    countNormal: document.getElementById("count-normal"),
    countAbnormal: document.getElementById("count-abnormal"),
    readingsTbody: document.getElementById("readings-tbody"),
    eventsTbody: document.getElementById("events-tbody"),
    lastRefresh: document.getElementById("last-refresh"),
  };

  let inFlight = false;
  let hasSuccessfulData = false;
  let hasMotorStatus = false;
  let backendOnline = false;
  let motorStatusStale = true;
  let activeCommandType = null;
  let activeCommandController = null;
  let commandGeneration = 0;
  let sliderInitialized = false;
  let lastReadingTimestampMs = null;

  function normalizeBaseUrl(raw) {
    if (!raw || typeof raw !== "string") {
      return "";
    }
    const trimmed = raw.trim().replace(/\/+$/, "");
    if (!trimmed) {
      return "";
    }
    try {
      const parsed = new URL(trimmed);
      if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
        return "";
      }
      return parsed.origin + parsed.pathname.replace(/\/+$/, "");
    } catch {
      return "";
    }
  }

  function resolveInitialApiBase() {
    const params = new URLSearchParams(window.location.search);
    const fromQuery = normalizeBaseUrl(params.get("api"));
    if (fromQuery) {
      localStorage.setItem(STORAGE_KEY, fromQuery);
      return fromQuery;
    }

    const fromStorage = normalizeBaseUrl(localStorage.getItem(STORAGE_KEY));
    if (fromStorage) {
      return fromStorage;
    }

    const host = window.location.hostname;
    if (host === "localhost" || host === "127.0.0.1") {
      return "http://localhost:8080";
    }
    return "";
  }

  function resolveStaleThresholdMs() {
    const params = new URLSearchParams(window.location.search);
    const parsed = Number(params.get("staleMs"));
    if (Number.isFinite(parsed) && parsed >= 1000) {
      return parsed;
    }
    return DEFAULT_STALE_THRESHOLD_MS;
  }

  const staleThresholdMs = resolveStaleThresholdMs();
  let apiBase = resolveInitialApiBase();
  elements.apiInput.value = apiBase;

  function getControlToken() {
    try {
      const raw = sessionStorage.getItem(TOKEN_STORAGE_KEY);
      return typeof raw === "string" ? raw.trim() : "";
    } catch {
      return "";
    }
  }

  function setControlToken(raw) {
    const trimmed = typeof raw === "string" ? raw.trim() : "";
    try {
      if (!trimmed) {
        sessionStorage.removeItem(TOKEN_STORAGE_KEY);
      } else {
        sessionStorage.setItem(TOKEN_STORAGE_KEY, trimmed);
      }
    } catch {
      // Ignore sessionStorage failures in restricted browser modes.
    }
    return trimmed;
  }

  function showCommandFeedback(message, variant = "neutral") {
    const el = elements.motorCommandFeedback;
    if (!message) {
      el.hidden = true;
      el.textContent = "";
      el.classList.remove("feedback-success", "feedback-error");
      return;
    }
    el.hidden = false;
    el.textContent = message;
    el.classList.toggle("feedback-success", variant === "success");
    el.classList.toggle("feedback-error", variant === "error");
  }

  function updateMotorControlsAvailability() {
    const hasValidUrl = Boolean(apiBase) && !(window.location.protocol === "https:" && apiBase.startsWith("http://"));
    const hasToken = getControlToken().length > 0;
    const baseReady = hasValidUrl && backendOnline && hasMotorStatus && !motorStatusStale && hasToken;
    const anyInFlight = activeCommandType !== null;
    elements.motorPwmSlider.disabled = !(baseReady && !anyInFlight);
    elements.motorSetPwmBtn.disabled = !(baseReady && !anyInFlight);
    elements.motorStartBtn.disabled = !(baseReady && !anyInFlight);
    elements.motorStopBtn.disabled = !(baseReady && activeCommandType !== "STOP");
  }

  elements.controlTokenInput.value = getControlToken();
  updateMotorControlsAvailability();

  function showNotice(message, isError = false) {
    if (!message) {
      elements.configNotice.hidden = true;
      elements.configNotice.textContent = "";
      elements.configNotice.classList.remove("notice-error");
      return;
    }
    elements.configNotice.hidden = false;
    elements.configNotice.textContent = message;
    elements.configNotice.classList.toggle("notice-error", isError);
  }

  function setBackendStatus(state, text) {
    elements.backendPill.dataset.state = state;
    elements.backendText.textContent = text;
  }

  function setEsp32Status(state, text) {
    elements.esp32Pill.dataset.state = state;
    elements.esp32Text.textContent = text;
  }

  async function fetchJson(path) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
    try {
      const response = await fetch(`${apiBase}${path}`, {
        method: "GET",
        headers: { Accept: "application/json" },
        signal: controller.signal,
      });
      if (!response.ok) {
        throw new Error(`HTTP ${response.status} on ${path}`);
      }
      return await response.json();
    } finally {
      clearTimeout(timer);
    }
  }

  function formatTimestamp(isoString) {
    if (!isoString) {
      return "—";
    }
    const ms = Date.parse(isoString);
    if (!Number.isFinite(ms)) {
      return String(isoString);
    }
    return new Date(ms).toLocaleTimeString([], {
      hour12: false,
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
    });
  }

  function formatNumber(value, decimals) {
    return typeof value === "number" && Number.isFinite(value)
      ? value.toFixed(decimals)
      : "—";
  }

  function updateEsp32Freshness(latestReceivedIso) {
    if (!latestReceivedIso) {
      lastReadingTimestampMs = null;
      setEsp32Status("waiting", "WAITING FOR DATA");
      return;
    }
    const parsedMs = Date.parse(latestReceivedIso);
    if (!Number.isFinite(parsedMs)) {
      setEsp32Status("waiting", "WAITING FOR DATA");
      return;
    }
    lastReadingTimestampMs = parsedMs;
    const ageMs = Date.now() - parsedMs;
    if (ageMs <= staleThresholdMs) {
      setEsp32Status("online", "ONLINE");
    } else {
      setEsp32Status("stale", `STALE (${Math.round(ageMs / 1000)}s)`);
    }
  }

  function renderReadingsTable(readings) {
    const tbody = elements.readingsTbody;
    tbody.replaceChildren();
    if (!Array.isArray(readings) || readings.length === 0) {
      const tr = document.createElement("tr");
      tr.className = "empty-row";
      const td = document.createElement("td");
      td.colSpan = 4;
      td.textContent = "No sensor readings recorded yet.";
      tr.appendChild(td);
      tbody.appendChild(tr);
      return;
    }

    for (const r of readings) {
      const tr = document.createElement("tr");
      const cells = [
        r && r.timeMs !== undefined ? String(r.timeMs) : "—",
        formatNumber(r?.accStd, 4),
        formatNumber(r?.gyroStd, 2),
        formatTimestamp(r?.receivedAt),
      ];
      for (const text of cells) {
        const td = document.createElement("td");
        td.textContent = text;
        tr.appendChild(td);
      }
      tbody.appendChild(tr);
    }
  }

  function renderEventsTable(events) {
    const tbody = elements.eventsTbody;
    tbody.replaceChildren();
    if (!Array.isArray(events) || events.length === 0) {
      const tr = document.createElement("tr");
      tr.className = "empty-row";
      const td = document.createElement("td");
      td.colSpan = 4;
      td.textContent = "No classification events recorded yet.";
      tr.appendChild(td);
      tbody.appendChild(tr);
      return;
    }

    for (const ev of events) {
      const tr = document.createElement("tr");
      const cls = typeof ev?.vibrationClass === "string" ? ev.vibrationClass : "UNKNOWN";
      if (cls === "ABNORMAL") {
        tr.className = "row-abnormal";
      } else if (cls === "NORMAL") {
        tr.className = "row-normal";
      }

      const cells = [
        ev && ev.timeMs !== undefined ? String(ev.timeMs) : "—",
        cls,
        formatNumber(ev?.severityScore, 2),
        formatTimestamp(ev?.receivedAt),
      ];
      cells.forEach((text, idx) => {
        const td = document.createElement("td");
        if (idx === 1) {
          td.className = "class-cell";
        }
        td.textContent = text;
        tr.appendChild(td);
      });
      tbody.appendChild(tr);
    }
  }

  function parseTimestampMs(raw) {
    if (typeof raw === "number" && Number.isFinite(raw) && raw >= 0) {
      return raw;
    }
    if (typeof raw === "string" && raw.trim()) {
      const parsed = Date.parse(raw);
      return Number.isFinite(parsed) ? parsed : null;
    }
    return null;
  }

  function renderMotorProtection(motor, updatedAtRaw, backendConnected) {
    if (!motor || typeof motor !== "object") {
      hasMotorStatus = false;
      motorStatusStale = true;
      elements.motorSection.dataset.stale = "false";
      elements.motorNote.textContent = "Waiting for motor telemetry";
      elements.motorStatusValue.textContent = "—";
      elements.motorStatusTile.dataset.state = "waiting";
      elements.protectionStateValue.textContent = "—";
      elements.protectionStateTile.dataset.state = "waiting";
      elements.motorPwmValue.textContent = "—";
      elements.motorPwmTile.dataset.state = "waiting";
      elements.motorLatchValue.textContent = "—";
      elements.motorLatchTile.dataset.state = "waiting";
      updateMotorControlsAvailability();
      return;
    }

    hasMotorStatus = true;
    const rawMotor = typeof motor.motorStatus === "string" ? motor.motorStatus.trim().toUpperCase() : "";
    const motorLabel = VALID_MOTOR_STATUSES.has(rawMotor) ? rawMotor : "UNKNOWN";
    elements.motorStatusValue.textContent = motorLabel;
    elements.motorStatusTile.dataset.state = motorLabel === "RUNNING" ? "normal" : "neutral";

    const rawProt = typeof motor.protectionState === "string" ? motor.protectionState.trim().toUpperCase() : "";
    const protLabel = VALID_PROTECTION_STATES.has(rawProt) ? rawProt : "UNKNOWN";
    elements.protectionStateValue.textContent = protLabel;
    if (protLabel === "NORMAL") {
      elements.protectionStateTile.dataset.state = "normal";
    } else if (protLabel === "WARNING") {
      elements.protectionStateTile.dataset.state = "warning";
    } else if (protLabel === "ABNORMAL" || protLabel === "SENSOR_FAULT") {
      elements.protectionStateTile.dataset.state = "danger";
    } else {
      elements.protectionStateTile.dataset.state = "neutral";
    }

    const validPwm = typeof motor.pwm === "number" && Number.isInteger(motor.pwm) && motor.pwm >= 0 && motor.pwm <= 255;
    elements.motorPwmValue.textContent = validPwm ? `${motor.pwm} / 255` : "—";
    elements.motorPwmTile.dataset.state = "neutral";
    if (!sliderInitialized && validPwm && motor.pwm > 0) {
      elements.motorPwmSlider.value = String(motor.pwm);
      elements.motorPwmTarget.textContent = `${motor.pwm} / 255`;
      sliderInitialized = true;
    }

    if (typeof motor.latched === "boolean") {
      elements.motorLatchValue.textContent = motor.latched ? "ACTIVE" : "CLEAR";
      elements.motorLatchTile.dataset.state = motor.latched ? "danger" : "neutral";
    } else {
      elements.motorLatchValue.textContent = "—";
      elements.motorLatchTile.dataset.state = "neutral";
    }

    if (!backendConnected) {
      motorStatusStale = true;
      elements.motorSection.dataset.stale = "true";
      elements.motorNote.textContent = "Stale — backend disconnected (last known state)";
      updateMotorControlsAvailability();
      return;
    }

    const updatedAtMs = parseTimestampMs(updatedAtRaw);
    if (updatedAtMs === null) {
      motorStatusStale = true;
      elements.motorSection.dataset.stale = "true";
      elements.motorNote.textContent = "Stale — motor status timestamp unavailable";
      updateMotorControlsAvailability();
      return;
    }

    const ageMs = Date.now() - updatedAtMs;
    if (ageMs > staleThresholdMs) {
      motorStatusStale = true;
      elements.motorSection.dataset.stale = "true";
      elements.motorNote.textContent = `Stale — motor status delayed (${Math.round(ageMs / 1000)}s)`;
    } else {
      motorStatusStale = false;
      elements.motorSection.dataset.stale = "false";
      elements.motorNote.textContent = "Live from ESP32 controller";
    }
    updateMotorControlsAvailability();
  }

  function renderDashboard(live, readings, topEvents, counts) {
    const latestEvent = live?.latestEvent ?? (Array.isArray(topEvents) && topEvents.length > 0 ? null : null);
    const liveReadings = Array.isArray(live?.recentReadings) ? live.recentReadings : [];
    const newestReading =
      liveReadings.length > 0
        ? liveReadings[liveReadings.length - 1]
        : Array.isArray(readings) && readings.length > 0
          ? readings[0]
          : null;

    if (latestEvent && typeof latestEvent.vibrationClass === "string") {
      elements.classCard.dataset.class = latestEvent.vibrationClass;
      elements.latestClass.textContent = latestEvent.vibrationClass;
      elements.latestSeverity.textContent = formatNumber(latestEvent.severityScore, 2);
      elements.latestEventTime.textContent =
        `Device time ${latestEvent.timeMs ?? "—"} ms · ${formatTimestamp(latestEvent.receivedAt)}`;
    } else {
      elements.classCard.dataset.class = "WAITING";
      elements.latestClass.textContent = "WAITING FOR DATA";
      elements.latestSeverity.textContent = "—";
      elements.latestEventTime.textContent = "No inference window received yet";
    }

    elements.latestAccStd.textContent = formatNumber(newestReading?.accStd, 4);
    elements.latestGyroStd.textContent = formatNumber(newestReading?.gyroStd, 2);

    const safeCounts = counts && typeof counts === "object" ? counts : {};
    elements.countBaseline.textContent = String(safeCounts.BASELINE ?? 0);
    elements.countNormal.textContent = String(safeCounts.NORMAL ?? 0);
    elements.countAbnormal.textContent = String(safeCounts.ABNORMAL ?? 0);

    renderReadingsTable(readings);
    renderEventsTable(topEvents);
    updateEsp32Freshness(newestReading?.receivedAt ?? latestEvent?.receivedAt ?? null);
    renderMotorProtection(
      live?.latestMotorStatus ?? null,
      live?.latestMotorStatusUpdatedAt ?? null,
      true
    );

    hasSuccessfulData = true;
    elements.lastRefresh.textContent = `Last successful refresh: ${new Date().toLocaleTimeString()}`;
  }

  async function refreshDashboard() {
    if (inFlight) {
      return;
    }

    if (!apiBase) {
      backendOnline = false;
      setBackendStatus("offline", "NOT CONFIGURED");
      setEsp32Status("waiting", "WAITING FOR DATA");
      updateMotorControlsAvailability();
      showNotice(
        "Backend API URL is not configured. Enter your HTTPS backend URL above (e.g., ?api=https://your-host) or run locally on http://localhost:8080.",
        false
      );
      if (!hasSuccessfulData) {
        renderReadingsTable([]);
        renderEventsTable([]);
      }
      return;
    }

    if (window.location.protocol === "https:" && apiBase.startsWith("http://")) {
      backendOnline = false;
      setBackendStatus("offline", "BLOCKED (HTTP)");
      updateMotorControlsAvailability();
      showNotice(
        "Mixed-content restriction: this HTTPS page cannot call a plain http:// backend. Configure an https:// backend URL.",
        true
      );
      return;
    }

    inFlight = true;
    try {
      const health = await fetchJson("/api/health");
      if (health?.status !== "ok") {
        throw new Error("Unexpected /api/health response");
      }

      const [live, readings, topEvents, counts] = await Promise.all([
        fetchJson("/api/live?recentLimit=30&topLimit=20"),
        fetchJson("/api/readings?limit=50"),
        fetchJson("/api/events/top?limit=20"),
        fetchJson("/api/counts"),
      ]);

      backendOnline = true;
      setBackendStatus("online", "CONNECTED");
      showNotice("");
      renderDashboard(live, readings, topEvents, counts);
    } catch (err) {
      backendOnline = false;
      setBackendStatus("offline", "DISCONNECTED");
      if (lastReadingTimestampMs !== null) {
        setEsp32Status("stale", "STALE (BACKEND OFFLINE)");
      }
      if (hasMotorStatus) {
        motorStatusStale = true;
        elements.motorSection.dataset.stale = "true";
        elements.motorNote.textContent = "Stale — backend disconnected (last known state)";
      }
      updateMotorControlsAvailability();
      showNotice(
        `Unable to reach backend at ${apiBase} (${err.message}). Retaining last known values and retrying…`,
        true
      );
      if (!hasSuccessfulData) {
        renderReadingsTable([]);
        renderEventsTable([]);
      }
    } finally {
      inFlight = false;
    }
  }

  elements.configForm.addEventListener("submit", (event) => {
    event.preventDefault();
    const normalized = normalizeBaseUrl(elements.apiInput.value);
    if (!normalized) {
      showNotice("Please enter a valid http:// or https:// backend URL.", true);
      return;
    }
    apiBase = normalized;
    elements.apiInput.value = apiBase;
    localStorage.setItem(STORAGE_KEY, apiBase);
    refreshDashboard();
  });

  async function sendMotorCommand(type, pwm) {
    if (activeCommandType === "STOP") {
      return;
    }
    if (activeCommandType !== null && type !== "STOP") {
      return;
    }
    const token = getControlToken();
    if (!apiBase || !backendOnline || !hasMotorStatus || motorStatusStale || !token) {
      updateMotorControlsAvailability();
      showCommandFeedback("Command blocked: backend, telemetry, or token unavailable.", "error");
      return;
    }

    const payload = { type };
    if (type === "SET_PWM") {
      if (!Number.isInteger(pwm) || pwm < 0 || pwm > 255) {
        showCommandFeedback("Invalid PWM: must be an integer between 0 and 255.", "error");
        return;
      }
      payload.pwm = pwm;
    }

    if (type === "STOP" && activeCommandController) {
      activeCommandController.abort();
    }

    const myGeneration = ++commandGeneration;
    const controller = new AbortController();
    activeCommandType = type;
    activeCommandController = controller;
    updateMotorControlsAvailability();
    showCommandFeedback(`Sending ${type}…`, "neutral");

    const timer = setTimeout(() => controller.abort(), COMMAND_TIMEOUT_MS);
    try {
      const response = await fetch(`${apiBase}/api/motor/command`, {
        method: "POST",
        headers: {
          Accept: "application/json",
          "Content-Type": "application/json",
          Authorization: `Bearer ${token}`,
        },
        body: JSON.stringify(payload),
        signal: controller.signal,
      });

      if (myGeneration !== commandGeneration) {
        return;
      }

      let data = null;
      try {
        data = await response.json();
      } catch {
        data = null;
      }

      if (myGeneration !== commandGeneration) {
        return;
      }

      if (!response.ok) {
        const errMsg = typeof data?.error === "string" && data.error ? data.error : `HTTP ${response.status}`;
        showCommandFeedback(`Command failed (${response.status}): ${errMsg}`, "error");
        return;
      }

      if (data?.accepted === true) {
        if (
          type === "SET_PWM" &&
          typeof data.requestedPwm === "number" &&
          Number.isInteger(data.requestedPwm) &&
          data.requestedPwm >= 0 &&
          data.requestedPwm <= 255
        ) {
          elements.motorPwmSlider.value = String(data.requestedPwm);
          elements.motorPwmTarget.textContent = `${data.requestedPwm} / 255`;
          sliderInitialized = true;
        }
        const appliedPwm = data.motorStatus?.pwm ?? "—";
        const reqPwm = data.requestedPwm ?? "—";
        showCommandFeedback(
          `ACK #${data.seq ?? "—"} ACCEPTED (${data.reason ?? "ok"}) · Applied ${appliedPwm}/255 · Requested ${reqPwm}/255`,
          "success"
        );
      } else {
        showCommandFeedback(
          `ACK #${data?.seq ?? "—"} REJECTED: ${data?.reason ?? "rejected"}`,
          "error"
        );
      }

      if (data?.motorStatus && typeof data.motorStatus === "object") {
        renderMotorProtection(data.motorStatus, Date.now(), true);
      }
      refreshDashboard();
    } catch (err) {
      if (myGeneration !== commandGeneration) {
        return;
      }
      const reason = err?.name === "AbortError" ? "Request timed out" : (err?.message || "Network error");
      showCommandFeedback(`Command error: ${reason}`, "error");
    } finally {
      clearTimeout(timer);
      if (myGeneration === commandGeneration) {
        activeCommandType = null;
        activeCommandController = null;
        updateMotorControlsAvailability();
      }
    }
  }

  elements.tokenForm.addEventListener("submit", (event) => {
    event.preventDefault();
    const saved = setControlToken(elements.controlTokenInput.value);
    elements.controlTokenInput.value = saved;
    updateMotorControlsAvailability();
    showCommandFeedback(
      saved ? "Control token saved in sessionStorage for this tab." : "Control token cleared.",
      "neutral"
    );
  });

  elements.clearTokenBtn.addEventListener("click", () => {
    setControlToken("");
    elements.controlTokenInput.value = "";
    updateMotorControlsAvailability();
    showCommandFeedback("Control token cleared.", "neutral");
  });

  elements.motorPwmSlider.addEventListener("input", () => {
    const val = Number(elements.motorPwmSlider.value);
    elements.motorPwmTarget.textContent = Number.isInteger(val) ? `${val} / 255` : "—";
  });

  elements.motorSetPwmBtn.addEventListener("click", () => {
    const val = Number(elements.motorPwmSlider.value);
    sendMotorCommand("SET_PWM", val);
  });

  elements.motorStartBtn.addEventListener("click", () => {
    sendMotorCommand("START");
  });

  elements.motorStopBtn.addEventListener("click", () => {
    sendMotorCommand("STOP");
  });

  elements.refreshBtn.addEventListener("click", () => {
    refreshDashboard();
  });

  refreshDashboard();
  setInterval(refreshDashboard, REFRESH_INTERVAL_MS);
})();
