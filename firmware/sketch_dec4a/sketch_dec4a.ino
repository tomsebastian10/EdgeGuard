#include <Wire.h>
#include <WiFi.h>
#include <math.h>
#include "secrets.h"

#define ENA 25
#define IN1 26
#define IN2 27

const int MPU_ADDR = 0x68;
const int WIN_SIZE = 32;
const int NUM_FEATS = 5;
const int NUM_CLASSES = 3;
const int MOTOR_PWM = 150;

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

void sendTelemetryTcp(uint32_t now_ms, int pred, const char* label, float a_std, float g_std) {
  if (WiFi.status() != WL_CONNECTED) {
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

  char payload[96];
  int len = snprintf(payload, sizeof(payload), "%lu,%d,%s,%.4f,%.2f\n",
                     (unsigned long)now_ms, pred, label, a_std, g_std);
  if (len <= 0 || len >= (int)sizeof(payload)) {
    return;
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

int16_t readWord() {
  uint8_t high = Wire.read();
  uint8_t low = Wire.read();
  return (int16_t)((high << 8) | low);
}

void setMotorRunning(bool run) {
  if (run) {
    digitalWrite(IN1, HIGH);
    digitalWrite(IN2, LOW);
    analogWrite(ENA, MOTOR_PWM);
  } else {
    analogWrite(ENA, 0);
    digitalWrite(IN1, LOW);
    digitalWrite(IN2, LOW);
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
  setMotorRunning(true);

  Wire.beginTransmission(MPU_ADDR);
  Wire.write(0x6B);
  Wire.write(0);
  Wire.endTransmission(true);

  connectWifiBounded();
}

void loop() {
  if (Serial.available() > 0) {
    char cmd = Serial.read();
    if (cmd == '1') {
      setMotorRunning(true);
      Serial.println("CMD:MOTOR_ON");
    } else if (cmd == '0') {
      setMotorRunning(false);
      Serial.println("CMD:MOTOR_OFF");
    }
  }

  uint32_t now_ms = 0;
  float a_mag = 0.0f, g_mag = 0.0f;

  if (readValidSample(now_ms, a_mag, g_mag)) {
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
      sendTelemetryTcp(now_ms, pred, CLASS_NAMES[pred], a_std, g_std);
      buf_idx = 0;
    }
  }

  delay(20);
}