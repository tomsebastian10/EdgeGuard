# EdgeGuard ESP32 Firmware (`sketch_dec4a`)

ESP32-WROOM firmware running local 32-sample TinyML vibration inference (`BASELINE`, `NORMAL`, `ABNORMAL`), L298N motor-protection state machine, and Wi-Fi TCP telemetry (`time_ms,pred_id,label,acc_std,gyro_std`).

## Hardware Pin Mapping

| Component | Signal | ESP32 GPIO / Address | Notes |
| --- | --- | --- | --- |
| MPU6050 (IMU) | `SDA` | `GPIO 21` | `Wire.begin(21, 22)` |
| MPU6050 (IMU) | `SCL` | `GPIO 22` | I2C address `0x68` |
| L298N Driver | `ENA` (PWM) | `GPIO 25` | 8-bit PWM (`0`–`255`) |
| L298N Driver | `IN1` | `GPIO 26` | Forward = `HIGH`, Stop = `LOW` |
| L298N Driver | `IN2` | `GPIO 27` | Forward = `LOW`, Stop = `LOW` |

## Motor Protection States & PWM

The motor always starts **OFF** (`PWM = 0`) after boot or reset and requires an explicit `'1'` Serial command to run.

| State | Trigger Condition | Motor PWM | Latch / Recovery |
| --- | --- | --- | --- |
| `NORMAL` | `BASELINE (0)` or `NORMAL (1)` window | `150` | Runs while `motorEnabled` is active |
| `WARNING` | 1st consecutive `ABNORMAL (2)` window | `95` | Auto-returns to `NORMAL` on next non-abnormal window |
| `ABNORMAL` | 2nd consecutive `ABNORMAL (2)` window (or unknown class) | `0` (stopped) | **Latched** (`PROT:ABNORMAL_LATCHED`) until `'R'` reset + `'1'` start |
| `SENSOR_FAULT` | No valid MPU6050 sample for `500 ms` | `0` (stopped) | **Latched** (`PROT:SENSOR_FAULT`) until sensor recovers + `'R'` reset + `'1'` start |

## Serial Commands (`115200` baud)

### Normal Operation
- `1` — Start motor (refused if sensor is unhealthy or a protection latch is active).
- `0` — Stop motor (`CMD:MOTOR_OFF`).
- `R` — Manual reset: clears `ABNORMAL` or `SENSOR_FAULT` latch **only if** valid MPU6050 samples are arriving, leaving the motor **OFF** (`PROT:MANUAL_RESET`). Issue `1` afterward to restart.

### Protection Simulation Mode (Serial-Only)
Simulation commands use the same protection state machine without altering real MPU6050 readings or sending simulated predictions over TCP.

- `T` — Enter simulation mode (`SIM:MODE_ON`).
- `W` — Inject 1st simulated `ABNORMAL` prediction → `SIM:PROT:WARNING` (PWM `95` if motor was running).
- `A` — Inject 2nd simulated `ABNORMAL` prediction → `SIM:PROT:ABNORMAL_LATCHED` (PWM `0`, latched).
- `N` — Inject simulated `NORMAL` prediction → recovers `WARNING` back to `NORMAL` (PWM `150`).
- `F` — Simulate sensor fault → `SIM:PROT:SENSOR_FAULT` (PWM `0`, latched).
- `R` — Attempt manual reset (succeeds only when real MPU6050 is healthy).
- `1` — Attempt manual start.
- `X` — Exit simulation mode safely with motor **OFF** (`SIM:MODE_OFF`).

## Demonstration Walkthrough

1. **Boot & Start**: Open Serial Monitor (`115200`). Confirm motor is OFF. Send `1` → motor runs at PWM `150` (`CMD:MOTOR_ON`).
2. **WARNING & Recovery**: Send `T`, then `W` → motor drops to PWM `95` (`SIM:PROT:WARNING`). Send `N` → motor returns to PWM `150` (`SIM:PROT:NORMAL`).
3. **ABNORMAL Latch & Recovery**: Send `W`, then `A` → motor stops (`SIM:PROT:ABNORMAL_LATCHED`). Send `1` → refused (`CMD:START_REFUSED protection_latched`). Send `R` → latch cleared, motor stays OFF (`PROT:MANUAL_RESET`). Send `1` → motor runs.
4. **Sensor Fault**: Send `F` (or disconnect MPU6050 SDA/SCL for >500 ms) → motor stops (`PROT:SENSOR_FAULT`). Reconnect sensor if unplugged, send `R` → `PROT:MANUAL_RESET`, then `1` → motor runs. Send `X` to exit simulation mode with motor OFF.

## Disabling Simulation for Production Builds

In `firmware/sketch_dec4a/sketch_dec4a.ino`, set:

```cpp
#define ENABLE_PROTECTION_SIMULATION 0
```

and recompile/upload to remove `T`, `W`, `A`, `N`, `F`, and `X` commands from the firmware binary.

