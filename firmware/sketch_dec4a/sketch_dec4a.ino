#include <Wire.h>
#include <WiFi.h>
#include <math.h>
#include "secrets.h"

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
bool simMode = false;
bool simSensorFault = false;
bool hasEverReadValidSample = false;
bool sensorHealthy = false;
uint32_t lastValidSampleMs = 0;

const uint32_t WIFI_CONNECT_TIMEOUT_MS = 5000;
const uint32_t TCP_CONNECT_TIMEOUT_MS = 1500;
const uint32_t TCP_WRITE_TIMEOUT_S = 1;
const uint32_t TCP_RECONNECT_COOLDOWN_MS = 3000;

WiFiClient tcpClient;
uint32_t lastTcpAttemptMs = 0;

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

void writeTcpPayload(const char* payload, int len) {
  if (WiFi.status() != WL_CONNECTED || len <= 0) {
    return;
  }

  if (!tcpClient.connected()) {
    uint32_t currentMs = millis();
    if (lastTcpAttemptMs != 0 && (currentMs - lastTcpAttemptMs) < TCP_RECONNECT_COOLDOWN_MS) {
      return;
    }
    lastTcpAttemptMs = currentMs;
    tcpClient.stop();
    if (!tcpClient.connect(SERVER_IP, SERVER_PORT, TCP_CONNECT_TIMEOUT_MS)) {
      Serial.print("TCP:CONNECT_FAILED wifi_status=");
      Serial.println((int)WiFi.status());
      return;
    }
    tcpClient.setTimeout(TCP_WRITE_TIMEOUT_S);
    Serial.println("TCP:CONNECTED");
  }

  size_t written = tcpClient.write((const uint8_t*)payload, (size_t)len);
  if (written != (size_t)len) {
    Serial.print("TCP:WRITE_FAILED bytes=");
    Serial.println((unsigned long)written);
    tcpClient.stop();
  } else {
    Serial.print("TCP:SENT bytes=");
    Serial.println((unsigned long)written);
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
  writeTcpPayload(payload, len);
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
  writeTcpPayload(payload, len);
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
    applyMotorPwm(MOTOR_PWM_WARNING);
  } else {
    applyMotorPwm(MOTOR_PWM_NORMAL);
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