#include <Wire.h>
#include <WiFi.h>
#include <lwip/sockets.h>
#include <errno.h>
#include <math.h>
#include "secrets.h"

#undef connect
#undef write
#undef read

// Set to 0 to disable Serial protection simulation commands for deployment builds
#define ENABLE_PROTECTION_SIMULATION 1

#define ENA 25
#define IN1 26
#define IN2 27

const int MPU_ADDR = 0x68;
const int WIN_SIZE = 32;
const int NUM_FEATS = 5;
const int NUM_CLASSES = 3;

const int MOTOR_PWM_NORMAL = 150;
const int MOTOR_PWM_WARNING = 95;
const int MOTOR_PWM_STOP = 0;
const uint32_t SENSOR_FAULT_TIMEOUT_MS = 500;
const size_t TCP_CMD_BUF_SIZE = 96;
const size_t TCP_MAX_RX_BYTES_PER_LOOP = 256;

enum ProtectionState {
  PROT_NORMAL = 0,
  PROT_WARNING = 1,
  PROT_ABNORMAL = 2,
  PROT_SENSOR_FAULT = 3
};

const float FEAT_MU[NUM_FEATS] = {
  0.06001691f, 0.20573342f, 0.06001691f, 4.84944805f, 17.46982860f
};
const float FEAT_SD[NUM_FEATS] = {
  0.07284067f, 0.24527974f, 0.07284067f, 6.26019086f, 22.57381589f
};
const float CLASS_BIAS[NUM_CLASSES] = {
  1.07564575f, -1.39729855f, 0.32165280f
};
// Row-major [5 features x 3 classes]
const float CLASS_W[NUM_FEATS][NUM_CLASSES] = {
  {-0.70506142f,  0.87566700f, -0.17060558f}, // acc_mag_std
  {-0.74792588f,  0.79223687f, -0.04431099f}, // acc_mag_ptp
  {-0.70506142f,  0.87566700f, -0.17060558f}, // acc_mag_ac_rms
  {-0.71163545f, -0.77178607f,  1.48342152f}, // gyro_mag_std
  {-0.70164497f,  0.18210382f,  0.51954116f}  // gyro_mag_ptp
};

const char* CLASS_NAMES[NUM_CLASSES] = {"BASELINE", "NORMAL", "ABNORMAL"};

float acc_buf[WIN_SIZE];
float gyro_buf[WIN_SIZE];
int buf_idx = 0;
uint32_t last_ms = 0;

ProtectionState protectionState = PROT_NORMAL;
bool motorEnabled = false;
bool protectionLatched = false;
int consecutiveAbnormal = 0;
int currentMotorPwm = 0;
int requestedMotorPwm = MOTOR_PWM_NORMAL;
bool simMode = false;
bool simSensorFault = false;
bool hasEverReadValidSample = false;
bool sensorHealthy = false;
uint32_t lastValidSampleMs = 0;

const uint32_t WIFI_CONNECT_TIMEOUT_MS = 5000;
const uint32_t TCP_CONNECT_TIMEOUT_MS = 1500;
const uint32_t TCP_RECONNECT_COOLDOWN_MS = 3000;
const uint32_t TCP_TELEMETRY_WRITE_DEADLINE_MS = 50;
const uint32_t TCP_ACK_WRITE_DEADLINE_MS = 20;

enum TcpConnState {
  TCP_DISCONNECTED = 0,
  TCP_CONNECTING = 1,
  TCP_CONNECTED = 2
};

WiFiClient tcpClient;
TcpConnState tcpConnState = TCP_DISCONNECTED;
int pendingConnectFd = -1;
uint32_t tcpConnectStartMs = 0;
uint32_t lastTcpAttemptMs = 0;
char tcpRxBuf[TCP_CMD_BUF_SIZE];
size_t tcpRxLen = 0;
bool tcpRxOverflow = false;
bool hasLastCmdSeq = false;
uint32_t lastHandledCmdSeq = 0;

void resetTcpCommandState() {
  tcpRxLen = 0;
  tcpRxOverflow = false;
  hasLastCmdSeq = false;
  lastHandledCmdSeq = 0;
}

void closeTcpConnection() {
  if (pendingConnectFd >= 0) {
    close(pendingConnectFd);
    pendingConnectFd = -1;
  }
  if (tcpClient.connected() || tcpClient.fd() >= 0) {
    tcpClient.stop();
  }
  tcpConnState = TCP_DISCONNECTED;
  resetTcpCommandState();
}

void handoffConnectedSocket(int fd) {
  if (tcpClient.connected() || tcpClient.fd() >= 0) {
    tcpClient.stop();
  }
  resetTcpCommandState();
  tcpClient = WiFiClient(fd);
  pendingConnectFd = -1;
  tcpConnState = TCP_CONNECTED;
  Serial.println("TCP:CONNECTED");
}

void serviceTcpConnection(bool allowInitiate) {
  if (WiFi.status() != WL_CONNECTED) {
    if (tcpConnState != TCP_DISCONNECTED || pendingConnectFd >= 0 || tcpClient.fd() >= 0) {
      closeTcpConnection();
    }
    return;
  }

  if (tcpConnState == TCP_CONNECTED) {
    if (!tcpClient.connected()) {
      closeTcpConnection();
    }
    return;
  }

  if (tcpConnState == TCP_CONNECTING) {
    if (pendingConnectFd < 0) {
      tcpConnState = TCP_DISCONNECTED;
      return;
    }

    if ((millis() - tcpConnectStartMs) >= TCP_CONNECT_TIMEOUT_MS) {
      Serial.println("TCP:CONNECT_TIMEOUT");
      lastTcpAttemptMs = millis();
      closeTcpConnection();
      return;
    }

    fd_set writeSet;
    fd_set errSet;
    FD_ZERO(&writeSet);
    FD_ZERO(&errSet);
    FD_SET(pendingConnectFd, &writeSet);
    FD_SET(pendingConnectFd, &errSet);

    struct timeval tvZero;
    tvZero.tv_sec = 0;
    tvZero.tv_usec = 0;

    int sel = select(pendingConnectFd + 1, nullptr, &writeSet, &errSet, &tvZero);
    if (sel < 0) {
      if (errno == EINTR) {
        return;
      }
      Serial.print("TCP:CONNECT_SELECT_ERR errno=");
      Serial.println(errno);
      lastTcpAttemptMs = millis();
      closeTcpConnection();
      return;
    }
    if (sel == 0) {
      return;
    }

    int sockerr = 0;
    socklen_t errLen = (socklen_t)sizeof(sockerr);
    if (getsockopt(pendingConnectFd, SOL_SOCKET, SO_ERROR, &sockerr, &errLen) < 0 || sockerr != 0) {
      Serial.print("TCP:CONNECT_FAILED err=");
      Serial.println(sockerr != 0 ? sockerr : errno);
      lastTcpAttemptMs = millis();
      closeTcpConnection();
      return;
    }

    int connectedFd = pendingConnectFd;
    pendingConnectFd = -1;
    handoffConnectedSocket(connectedFd);
    return;
  }

  if (!allowInitiate) {
    return;
  }

  uint32_t currentMs = millis();
  if (lastTcpAttemptMs != 0 && (currentMs - lastTcpAttemptMs) < TCP_RECONNECT_COOLDOWN_MS) {
    return;
  }
  lastTcpAttemptMs = currentMs;

  struct sockaddr_in serverAddr;
  memset(&serverAddr, 0, sizeof(serverAddr));
  serverAddr.sin_family = AF_INET;
  serverAddr.sin_port = htons(SERVER_PORT);
  if (inet_pton(AF_INET, SERVER_IP, &serverAddr.sin_addr) != 1) {
    Serial.println("TCP:INVALID_SERVER_IP");
    return;
  }

  int fd = socket(AF_INET, SOCK_STREAM, 0);
  if (fd < 0) {
    Serial.print("TCP:SOCKET_ERR errno=");
    Serial.println(errno);
    return;
  }

  int flags = fcntl(fd, F_GETFL, 0);
  if (flags < 0 || fcntl(fd, F_SETFL, flags | O_NONBLOCK) < 0) {
    Serial.print("TCP:FCNTL_ERR errno=");
    Serial.println(errno);
    close(fd);
    return;
  }

  int res = lwip_connect(fd, (struct sockaddr *)&serverAddr, sizeof(serverAddr));
  if (res == 0) {
    handoffConnectedSocket(fd);
    return;
  }

  if (errno == EINPROGRESS) {
    pendingConnectFd = fd;
    tcpConnectStartMs = currentMs;
    tcpConnState = TCP_CONNECTING;
    return;
  }

  Serial.print("TCP:CONNECT_ERR errno=");
  Serial.println(errno);
  close(fd);
}

void connectWifiBounded() {
  WiFi.mode(WIFI_STA);
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
  uint32_t startMs = millis();
  while (WiFi.status() != WL_CONNECTED && (millis() - startMs) < WIFI_CONNECT_TIMEOUT_MS) {
    delay(100);
  }
  if (WiFi.status() == WL_CONNECTED) {
    Serial.print("WIFI:CONNECTED ");
    Serial.println(WiFi.localIP());
  } else {
    Serial.println("WIFI:TIMEOUT");
  }
}

const char* motorStatusLabel() {
  return (motorEnabled && currentMotorPwm > 0) ? "RUNNING" : "OFF";
}

const char* protectionStateLabel(ProtectionState state) {
  switch (state) {
    case PROT_WARNING:
      return "WARNING";
    case PROT_ABNORMAL:
      return "ABNORMAL";
    case PROT_SENSOR_FAULT:
      return "SENSOR_FAULT";
    case PROT_NORMAL:
    default:
      return "NORMAL";
  }
}

void writeTcpPayload(const char* payload, int len, uint32_t maxWaitMs, bool allowReconnect) {
  if (WiFi.status() != WL_CONNECTED || payload == nullptr || len <= 0) {
    return;
  }

  serviceTcpConnection(allowReconnect);
  if (tcpConnState != TCP_CONNECTED || !tcpClient.connected()) {
    return;
  }

  int sockFd = tcpClient.fd();
  if (sockFd < 0) {
    closeTcpConnection();
    return;
  }

  size_t totalSent = 0;
  const size_t totalLen = (size_t)len;
  const uint32_t startMs = millis();

  while (totalSent < totalLen) {
    uint32_t elapsedMs = millis() - startMs;
    if (elapsedMs >= maxWaitMs) {
      break;
    }
    uint32_t remainingMs = maxWaitMs - elapsedMs;

    fd_set writeSet;
    FD_ZERO(&writeSet);
    FD_SET(sockFd, &writeSet);

    struct timeval tv;
    tv.tv_sec = (long)(remainingMs / 1000UL);
    tv.tv_usec = (long)((remainingMs % 1000UL) * 1000UL);

    int sel = select(sockFd + 1, nullptr, &writeSet, nullptr, &tv);
    if (sel < 0) {
      if (errno == EINTR) {
        continue;
      }
      Serial.print("TCP:SELECT_ERR errno=");
      Serial.println(errno);
      break;
    }
    if (sel == 0) {
      break;
    }

    ssize_t res = send(sockFd, payload + totalSent, totalLen - totalSent, MSG_DONTWAIT);
    if (res > 0) {
      totalSent += (size_t)res;
    } else if (res < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
      continue;
    } else {
      Serial.print("TCP:SEND_ERR errno=");
      Serial.println(res < 0 ? errno : 0);
      break;
    }
  }

  if (totalSent != totalLen) {
    Serial.print("TCP:WRITE_INCOMPLETE sent=");
    Serial.print((unsigned long)totalSent);
    Serial.print("/");
    Serial.println((unsigned long)totalLen);
    closeTcpConnection();
  }
}

void sendTelemetryTcp(uint32_t now_ms, int pred, const char* label, float a_std, float g_std) {
  char payload[160];
  int len;
  if (!simMode) {
    len = snprintf(payload, sizeof(payload), "%lu,%d,%s,%.4f,%.2f,%s,%s,%d,%d\n",
                   (unsigned long)now_ms, pred, label, a_std, g_std,
                   motorStatusLabel(), protectionStateLabel(protectionState),
                   currentMotorPwm, protectionLatched ? 1 : 0);
  } else {
    len = snprintf(payload, sizeof(payload), "%lu,%d,%s,%.4f,%.2f\n",
                   (unsigned long)now_ms, pred, label, a_std, g_std);
  }
  if (len <= 0 || len >= (int)sizeof(payload)) {
    return;
  }
  writeTcpPayload(payload, len, TCP_TELEMETRY_WRITE_DEADLINE_MS, true);
}

void sendMotorStatusTcp() {
  char payload[96];
  int len = snprintf(payload, sizeof(payload), "STATUS,%lu,%s,%s,%d,%d\n",
                     (unsigned long)millis(),
                     motorStatusLabel(),
                     protectionStateLabel(protectionState),
                     currentMotorPwm,
                     protectionLatched ? 1 : 0);
  if (len <= 0 || len >= (int)sizeof(payload)) {
    return;
  }
  writeTcpPayload(payload, len, TCP_TELEMETRY_WRITE_DEADLINE_MS, true);
}

void sendCommandAckTcp(uint32_t seq, bool accepted, const char* reason) {
  char payload[128];
  int len = snprintf(payload, sizeof(payload), "ACK,%lu,%s,%s,%s,%s,%d,%d,%d\n",
                     (unsigned long)seq,
                     accepted ? "ACCEPTED" : "REJECTED",
                     reason,
                     motorStatusLabel(),
                     protectionStateLabel(protectionState),
                     currentMotorPwm,
                     requestedMotorPwm,
                     protectionLatched ? 1 : 0);
  if (len <= 0 || len >= (int)sizeof(payload)) {
    return;
  }
  writeTcpPayload(payload, len, TCP_ACK_WRITE_DEADLINE_MS, false);
}

int16_t readWord() {
  uint8_t high = Wire.read();
  uint8_t low = Wire.read();
  return (int16_t)((high << 8) | low);
}

void applyMotorPwm(int pwm) {
  int clamped = pwm;
  if (clamped < 0) clamped = 0;
  if (clamped > 255) clamped = 255;

  currentMotorPwm = clamped;
  if (clamped == 0) {
    analogWrite(ENA, 0);
    digitalWrite(IN1, LOW);
    digitalWrite(IN2, LOW);
  } else {
    digitalWrite(IN1, HIGH);
    digitalWrite(IN2, LOW);
    analogWrite(ENA, clamped);
  }
}

void syncMotorOutput() {
  if (!motorEnabled || protectionLatched || !sensorHealthy ||
      protectionState == PROT_ABNORMAL || protectionState == PROT_SENSOR_FAULT) {
    applyMotorPwm(MOTOR_PWM_STOP);
    return;
  }

  if (protectionState == PROT_WARNING) {
    int cappedPwm = requestedMotorPwm < MOTOR_PWM_WARNING ? requestedMotorPwm : MOTOR_PWM_WARNING;
    applyMotorPwm(cappedPwm);
  } else {
    applyMotorPwm(requestedMotorPwm);
  }
}

void enterSensorFault(bool isSimulated) {
  sensorHealthy = false;
  motorEnabled = false;
  protectionLatched = true;
  consecutiveAbnormal = 0;
  applyMotorPwm(MOTOR_PWM_STOP);

  if (protectionState != PROT_SENSOR_FAULT) {
    protectionState = PROT_SENSOR_FAULT;
    if (isSimulated) {
      Serial.println("SIM:PROT:SENSOR_FAULT");
    } else {
      Serial.println("PROT:SENSOR_FAULT");
      sendMotorStatusTcp();
    }
  }
}

void applyProtectionPrediction(int pred, bool isSimulated) {
  if (protectionLatched || protectionState == PROT_ABNORMAL || protectionState == PROT_SENSOR_FAULT) {
    motorEnabled = false;
    applyMotorPwm(MOTOR_PWM_STOP);
    return;
  }

  if (pred < 0 || pred >= NUM_CLASSES) {
    protectionState = PROT_ABNORMAL;
    protectionLatched = true;
    motorEnabled = false;
    consecutiveAbnormal = 0;
    applyMotorPwm(MOTOR_PWM_STOP);
    Serial.println(isSimulated ? "SIM:PROT:ABNORMAL_LATCHED" : "PROT:ABNORMAL_LATCHED");
    if (!isSimulated) {
      sendMotorStatusTcp();
    }
    return;
  }

  if (pred == 2) {
    consecutiveAbnormal++;
    if (consecutiveAbnormal == 1) {
      bool transitioned = (protectionState != PROT_WARNING);
      if (transitioned) {
        protectionState = PROT_WARNING;
        Serial.println(isSimulated ? "SIM:PROT:WARNING" : "PROT:WARNING");
      }
      syncMotorOutput();
      if (!isSimulated && transitioned) {
        sendMotorStatusTcp();
      }
    } else {
      protectionState = PROT_ABNORMAL;
      protectionLatched = true;
      motorEnabled = false;
      applyMotorPwm(MOTOR_PWM_STOP);
      Serial.println(isSimulated ? "SIM:PROT:ABNORMAL_LATCHED" : "PROT:ABNORMAL_LATCHED");
      if (!isSimulated) {
        sendMotorStatusTcp();
      }
    }
    return;
  }

  // Normal (1) or Baseline (0) prediction
  consecutiveAbnormal = 0;
  if (protectionState == PROT_WARNING) {
    protectionState = PROT_NORMAL;
    Serial.println(isSimulated ? "SIM:PROT:NORMAL" : "PROT:NORMAL");
    syncMotorOutput();
    if (!isSimulated) {
      sendMotorStatusTcp();
    }
  }
}

void handleManualStart() {
  if (protectionLatched || protectionState == PROT_ABNORMAL || protectionState == PROT_SENSOR_FAULT) {
    Serial.println("CMD:START_REFUSED protection_latched");
    return;
  }
  bool sensorFresh = hasEverReadValidSample &&
                     sensorHealthy &&
                     ((millis() - lastValidSampleMs) < SENSOR_FAULT_TIMEOUT_MS);
  if (!sensorFresh) {
    Serial.println("CMD:START_REFUSED sensor_unhealthy");
    return;
  }
  motorEnabled = true;
  syncMotorOutput();
  Serial.println("CMD:MOTOR_ON");
  if (!simMode) {
    sendMotorStatusTcp();
  }
}

void handleManualStop() {
  motorEnabled = false;
  applyMotorPwm(MOTOR_PWM_STOP);
  Serial.println("CMD:MOTOR_OFF");
  if (!simMode) {
    sendMotorStatusTcp();
  }
}

void handleManualReset() {
  bool realSensorHealthy = hasEverReadValidSample &&
                           ((millis() - lastValidSampleMs) < SENSOR_FAULT_TIMEOUT_MS);
  if (!realSensorHealthy) {
    Serial.println("CMD:RESET_REFUSED sensor_unhealthy");
    return;
  }

  simSensorFault = false;
  sensorHealthy = true;
  protectionLatched = false;
  consecutiveAbnormal = 0;
  motorEnabled = false;
  protectionState = PROT_NORMAL;
  applyMotorPwm(MOTOR_PWM_STOP);
  Serial.println("PROT:MANUAL_RESET");
  if (!simMode) {
    sendMotorStatusTcp();
  }
}

bool parseStrictUint32(const char* str, size_t len, uint32_t &outVal) {
  if (str == nullptr || len == 0) {
    return false;
  }
  uint64_t acc = 0;
  for (size_t i = 0; i < len; i++) {
    char c = str[i];
    if (c < '0' || c > '9') {
      return false;
    }
    acc = (acc * 10ULL) + (uint64_t)(c - '0');
    if (acc > 0xFFFFFFFFULL) {
      return false;
    }
  }
  outVal = (uint32_t)acc;
  return true;
}

bool parseStrictPwm(const char* str, size_t len, int &outPwm) {
  uint32_t val = 0;
  if (!parseStrictUint32(str, len, val) || val > 255U) {
    return false;
  }
  outPwm = (int)val;
  return true;
}

bool isLocalSensorFresh() {
  return hasEverReadValidSample &&
         sensorHealthy &&
         ((millis() - lastValidSampleMs) < SENSOR_FAULT_TIMEOUT_MS);
}

void processTcpCommandLine(const char* line) {
  if (line == nullptr || strncmp(line, "CMD,", 4) != 0) {
    Serial.println("CMD:IGNORED_NON_CMD");
    return;
  }

  const char* seqStart = line + 4;
  const char* seqComma = strchr(seqStart, ',');
  if (seqComma == nullptr) {
    Serial.println("CMD:MALFORMED_NO_SEQ_COMMA");
    return;
  }

  uint32_t seq = 0;
  if (!parseStrictUint32(seqStart, (size_t)(seqComma - seqStart), seq) || seq == 0) {
    Serial.println("CMD:MALFORMED_SEQ");
    return;
  }

  if (hasLastCmdSeq && seq <= lastHandledCmdSeq) {
    const char* dupReason = (seq == lastHandledCmdSeq) ? "duplicate_seq" : "out_of_order_seq";
    Serial.print("CMD:SEQ_REJECTED ");
    Serial.println(dupReason);
    sendCommandAckTcp(seq, false, dupReason);
    return;
  }
  hasLastCmdSeq = true;
  lastHandledCmdSeq = seq;

  const char* cmdStart = seqComma + 1;
  const char* cmdComma = strchr(cmdStart, ',');

  if (cmdComma == nullptr) {
    if (strcmp(cmdStart, "STOP") == 0) {
      motorEnabled = false;
      applyMotorPwm(MOTOR_PWM_STOP);
      Serial.println("CMD:TCP_STOP");
      sendCommandAckTcp(seq, true, "ok");
      return;
    }

    if (strcmp(cmdStart, "START") == 0) {
      if (simMode) {
        Serial.println("CMD:TCP_START_REJECTED simulation_active");
        sendCommandAckTcp(seq, false, "simulation_active");
        return;
      }
      if (protectionLatched || protectionState == PROT_ABNORMAL || protectionState == PROT_SENSOR_FAULT) {
        motorEnabled = false;
        applyMotorPwm(MOTOR_PWM_STOP);
        Serial.println("CMD:TCP_START_REJECTED protection_latched");
        sendCommandAckTcp(seq, false, "protection_latched");
        return;
      }
      if (!isLocalSensorFresh()) {
        Serial.println("CMD:TCP_START_REJECTED sensor_unhealthy");
        sendCommandAckTcp(seq, false, "sensor_unhealthy");
        return;
      }
      if (requestedMotorPwm <= 0) {
        Serial.println("CMD:TCP_START_REJECTED requested_pwm_zero");
        sendCommandAckTcp(seq, false, "requested_pwm_zero");
        return;
      }
      motorEnabled = true;
      syncMotorOutput();
      Serial.println("CMD:TCP_START_OK");
      sendCommandAckTcp(seq, true, "ok");
      return;
    }

    Serial.println("CMD:TCP_INVALID_COMMAND");
    sendCommandAckTcp(seq, false, "invalid_command");
    return;
  }

  size_t cmdLen = (size_t)(cmdComma - cmdStart);
  const char* argStart = cmdComma + 1;
  if (cmdLen == 7 && strncmp(cmdStart, "SET_PWM", 7) == 0 && strchr(argStart, ',') == nullptr) {
    int newPwm = 0;
    if (!parseStrictPwm(argStart, strlen(argStart), newPwm)) {
      Serial.println("CMD:TCP_SET_PWM_REJECTED invalid_pwm");
      sendCommandAckTcp(seq, false, "invalid_pwm");
      return;
    }
    if (simMode) {
      Serial.println("CMD:TCP_SET_PWM_REJECTED simulation_active");
      sendCommandAckTcp(seq, false, "simulation_active");
      return;
    }
    if (protectionLatched || protectionState == PROT_ABNORMAL || protectionState == PROT_SENSOR_FAULT) {
      Serial.println("CMD:TCP_SET_PWM_REJECTED protection_latched");
      sendCommandAckTcp(seq, false, "protection_latched");
      return;
    }
    requestedMotorPwm = newPwm;
    if (motorEnabled) {
      syncMotorOutput();
    }
    Serial.print("CMD:TCP_SET_PWM_OK ");
    Serial.println(requestedMotorPwm);
    sendCommandAckTcp(seq, true, "ok");
    return;
  }

  Serial.println("CMD:TCP_INVALID_COMMAND");
  sendCommandAckTcp(seq, false, "invalid_command");
}

void pollTcpCommands() {
  if (!tcpClient.connected()) {
    if (tcpRxLen > 0 || tcpRxOverflow || hasLastCmdSeq) {
      resetTcpCommandState();
    }
    return;
  }

  size_t bytesRead = 0;
  while (tcpClient.connected() && tcpClient.available() > 0 && bytesRead < TCP_MAX_RX_BYTES_PER_LOOP) {
    int ch = tcpClient.read();
    if (ch < 0) {
      break;
    }
    bytesRead++;

    if (ch == '\r') {
      continue;
    }
    if (ch == '\n') {
      if (tcpRxOverflow) {
        Serial.println("CMD:RX_OVERSIZED");
        tcpRxLen = 0;
        tcpRxOverflow = false;
      } else if (tcpRxLen > 0) {
        tcpRxBuf[tcpRxLen] = '\0';
        processTcpCommandLine(tcpRxBuf);
        tcpRxLen = 0;
      }
      continue;
    }

    if (tcpRxLen < (TCP_CMD_BUF_SIZE - 1)) {
      tcpRxBuf[tcpRxLen++] = (char)ch;
    } else {
      tcpRxOverflow = true;
    }
  }
}

void handleSerialCommand(char cmd) {
  if (cmd == '\r' || cmd == '\n' || cmd == ' ') {
    return;
  }

  switch (cmd) {
    case '1':
      handleManualStart();
      break;
    case '0':
      handleManualStop();
      break;
    case 'R':
    case 'r':
      handleManualReset();
      break;
#if ENABLE_PROTECTION_SIMULATION
    case 'T':
    case 't':
      simMode = true;
      Serial.println("SIM:MODE_ON");
      break;
    case 'X':
    case 'x':
      simMode = false;
      simSensorFault = false;
      motorEnabled = false;
      applyMotorPwm(MOTOR_PWM_STOP);
      if (!protectionLatched) {
        protectionState = PROT_NORMAL;
        consecutiveAbnormal = 0;
      }
      Serial.println("SIM:MODE_OFF");
      sendMotorStatusTcp();
      break;
    case 'W':
    case 'w':
      if (!simMode) {
        Serial.println("SIM:REFUSED send_T_first");
      } else {
        Serial.println("SIM:INJECT_ABNORMAL");
        applyProtectionPrediction(2, true);
      }
      break;
    case 'A':
    case 'a':
      if (!simMode) {
        Serial.println("SIM:REFUSED send_T_first");
      } else {
        Serial.println("SIM:INJECT_ABNORMAL");
        applyProtectionPrediction(2, true);
      }
      break;
    case 'N':
    case 'n':
      if (!simMode) {
        Serial.println("SIM:REFUSED send_T_first");
      } else {
        Serial.println("SIM:INJECT_NORMAL");
        applyProtectionPrediction(1, true);
      }
      break;
    case 'F':
    case 'f':
      if (!simMode) {
        Serial.println("SIM:REFUSED send_T_first");
      } else {
        simSensorFault = true;
        Serial.println("SIM:INJECT_SENSOR_FAULT");
        enterSensorFault(true);
      }
      break;
#endif
    default:
      break;
  }
}

bool readValidSample(uint32_t &now_ms, float &a_mag, float &g_mag) {
  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x3B);
  Wire.endTransmission(false);
  Wire.requestFrom(MPU_ADDR, 14, true);

  if (Wire.available() != 14) return false;

  int16_t ax = readWord();
  int16_t ay = readWord();
  int16_t az = readWord();
  int16_t temp = readWord();
  int16_t gx = readWord();
  int16_t gy = readWord();
  int16_t gz = readWord();

  float ax_g = ax / 16384.0f;
  float ay_g = ay / 16384.0f;
  float az_g = az / 16384.0f;
  float gx_dps = gx / 131.0f;
  float gy_dps = gy / 131.0f;
  float gz_dps = gz / 131.0f;
  float temp_c = temp / 340.0f + 36.53f;

  // Reject zeroed/corrupt frames observed during dataset inspection
  if (temp_c < 40.0f || temp_c > 60.0f) return false;
  if (fabs(gx_dps) > 100.0f || fabs(gy_dps) > 100.0f || fabs(gz_dps) > 100.0f) return false;

  now_ms = millis();
  a_mag = sqrtf(ax_g * ax_g + ay_g * ay_g + az_g * az_g);
  g_mag = sqrtf(gx_dps * gx_dps + gy_dps * gy_dps + gz_dps * gz_dps);
  return true;
}

int classifyWindow(float &a_std, float &g_std) {
  float a_sum = 0.0f, g_sum = 0.0f;
  float a_min = acc_buf[0], a_max = acc_buf[0];
  float g_min = gyro_buf[0], g_max = gyro_buf[0];

  for (int i = 0; i < WIN_SIZE; i++) {
    float a = acc_buf[i];
    float g = gyro_buf[i];
    a_sum += a;
    g_sum += g;
    if (a < a_min) a_min = a;
    if (a > a_max) a_max = a;
    if (g < g_min) g_min = g;
    if (g > g_max) g_max = g;
  }

  float a_mean = a_sum / WIN_SIZE;
  float g_mean = g_sum / WIN_SIZE;
  float a_var = 0.0f, g_var = 0.0f;

  for (int i = 0; i < WIN_SIZE; i++) {
    float da = acc_buf[i] - a_mean;
    float dg = gyro_buf[i] - g_mean;
    a_var += da * da;
    g_var += dg * dg;
  }

  a_std = sqrtf(a_var / WIN_SIZE);
  float a_ptp = a_max - a_min;
  float a_ac_rms = a_std;
  g_std = sqrtf(g_var / WIN_SIZE);
  float g_ptp = g_max - g_min;

  float feats[NUM_FEATS] = {a_std, a_ptp, a_ac_rms, g_std, g_ptp};
  float scores[NUM_CLASSES];

  for (int c = 0; c < NUM_CLASSES; c++) {
    scores[c] = CLASS_BIAS[c];
  }
  for (int f = 0; f < NUM_FEATS; f++) {
    float z = (feats[f] - FEAT_MU[f]) / FEAT_SD[f];
    for (int c = 0; c < NUM_CLASSES; c++) {
      scores[c] += z * CLASS_W[f][c];
    }
  }

  int best = 0;
  for (int c = 1; c < NUM_CLASSES; c++) {
    if (scores[c] > scores[best]) best = c;
  }
  return best;
}

void setup() {
  Serial.begin(115200);
  Wire.begin(21, 22);

  pinMode(ENA, OUTPUT);
  pinMode(IN1, OUTPUT);
  pinMode(IN2, OUTPUT);
  motorEnabled = false;
  applyMotorPwm(MOTOR_PWM_STOP);

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x6B);
  Wire.write(0);
  Wire.endTransmission(true);

  connectWifiBounded();
  lastValidSampleMs = millis();
}

void loop() {
  while (Serial.available() > 0) {
    char cmd = (char)Serial.read();
    handleSerialCommand(cmd);
  }
  serviceTcpConnection(false);
  pollTcpCommands();

  uint32_t now_ms = 0;
  float a_mag = 0.0f, g_mag = 0.0f;

  if (readValidSample(now_ms, a_mag, g_mag)) {
    lastValidSampleMs = now_ms;
    hasEverReadValidSample = true;
    if (!simSensorFault) {
      sensorHealthy = true;
    }

    if (last_ms > 0 && (now_ms - last_ms) > 60) {
      buf_idx = 0;
    }
    last_ms = now_ms;
    acc_buf[buf_idx] = a_mag;
    gyro_buf[buf_idx] = g_mag;
    buf_idx++;

    if (buf_idx >= WIN_SIZE) {
      float a_std = 0.0f, g_std = 0.0f;
      int pred = classifyWindow(a_std, g_std);
      Serial.print(now_ms);
      Serial.print(",");
      Serial.print(pred);
      Serial.print(",");
      Serial.print(CLASS_NAMES[pred]);
      Serial.print(",acc_std=");
      Serial.print(a_std, 4);
      Serial.print(",gyro_std=");
      Serial.println(g_std, 2);
      if (!simMode) {
        applyProtectionPrediction(pred, false);
      }
      sendTelemetryTcp(now_ms, pred, CLASS_NAMES[pred], a_std, g_std);
      buf_idx = 0;
    }
  } else if ((millis() - lastValidSampleMs) >= SENSOR_FAULT_TIMEOUT_MS) {
    enterSensorFault(false);
  }

  delay(20);
}