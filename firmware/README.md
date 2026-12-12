# QuakeAlert Sensor Node Firmware (ESP32 + MPU6050)

Firmware for the crowdsourced earthquake sensor node built with an **ESP32** and an **MPU6050 (GY-521)** accelerometer.

## Hardware Requirements

- **ESP32 DevKit** (or compatible ESP32 board)
- **MPU6050 (GY-521) accelerometer module**
- 4x female-to-female jumper wires

## Wiring (Pinout)

Matches the default I2C pins in [`src/config.h`](src/config.h#L157-L158) (`SDA_PIN 21`, `SCL_PIN 22`):

| MPU6050 (GY-521) Pin | ESP32 Pin | Description |
| --- | --- | --- |
| `VCC` | `3V3` | 3.3V power |
| `GND` | `GND` | Ground |
| `SDA` | `GPIO 21` (`D21`) | I2C data |
| `SCL` | `GPIO 22` (`D22`) | I2C clock |

> **Note:** Mount the sensor on a rigid, level surface so ground-motion readings stay stable.

## Configuration & Flashing

1. Copy `src/secrets.h.example` to `src/secrets.h` and fill in your Wi-Fi and MQTT credentials.
2. Build and flash using PlatformIO:
   ```bash
   pio run -t upload
   ```
3. Open the serial monitor to verify MPU6050 initialization:
   ```bash
   pio device monitor
   ```

## Over-the-Air (OTA) Firmware Updates

Once a node is flashed with **`7.1.2` or newer** via USB, future firmware updates are delivered over **Signed HTTPS OTA** without needing a USB cable. See [docs/FIRMWARE_OTA_RUNBOOK.md](../docs/FIRMWARE_OTA_RUNBOOK.md) for the signing, upload, MQTT `"ota"` trigger, and 120-second auto-rollback workflow.
