# QuakeAlert Hardware & Sensor Onboarding Guide (`DOC-001`)

This guide covers building, flashing, and registering a public **Regular Node** ESP32 seismic sensor for QuakeAlert Beta 1.

---

## 1. Bill of Materials (BOM)

| Component | Specification | Notes |
|---|---|---|
| Microcontroller | ESP32 DevKit (`esp32dev`, Wi-Fi 2.4 GHz) | Must support 2.4 GHz 802.11 b/g/n |
| Accelerometer | MPU-6050 (GY-521 breakout, 3.3 V / I2C) | Configured for ±4 g (`8192 LSB/g`, `DATA_RATIO = 980.665 / 8192.0`) |
| Power | Regulated 5 V USB power supply + cable | Continuous operation; avoid loose breadboard power |
| Enclosure | Rigid mount on a structural wall or floor | Loose mounting causes false vibration triggers |

---

## 2. Wiring Pinout (from `firmware/src/config.h`)

| MPU-6050 Pin | ESP32 GPIO | Constant in `firmware/src/config.h` |
|---|---|---|
| `VCC` | `3V3` | — |
| `GND` | `GND` | — |
| `SDA` | `GPIO 21` | `SDA_PIN 21` |
| `SCL` | `GPIO 22` | `SCL_PIN 22` |
| `INT` | `GPIO 15` | `INTERRUPT_PIN 15` |
| Status LED (on-board) | `GPIO 2` | `LED_BUILTIN_PIN 2` |

---

## 3. Flashing Official Beta 1 Firmware

For Beta 1, public nodes connect to `broker.quakealert.web.id:8883` (TLS) using the official pre-built firmware `.bin` published on the GitHub Release page (which embeds the write-only `quakealert-node` MQTT credential scoped to `sensor/+/trigger` and `sensor/+/heartbeat`).

1. Download the official firmware `.bin` and `SHA256SUMS.txt` from the GitHub Release, and verify the SHA-256 checksum.
2. Connect the ESP32 via USB and flash with `esptool.py` (or ESP Web Flasher):
   ```bash
   esptool.py --chip esp32 --baud 460800 write_flash 0x10000 quakealert-esp32-beta1.bin
   ```
3. On first boot without Wi-Fi credentials in NVS, the ESP32 starts a WPA2-protected SoftAP named **`QuakeSetup`** (`192.168.4.1`; default passphrase `QuakeAlertSetup26`, or custom `SECRET_SOFTAP_PASS` in `secrets.h` for private builds).

---

## 4. Onboarding via the Android "Add a Sensor" Wizard

**Requirement:** Android 10+ (API 29+) is required for automatic `WifiNetworkSpecifier` SoftAP binding to `QuakeSetup`.

1. Open the QuakeAlert Android app → **Sensors** tab → **Add a Sensor**.
2. **Location:** Place the map pin at the sensor's physical installation site and enter a clear place name (do not include `NODE-` IDs or repeated characters). Tap **Continue** — the app registers a `Pending` identity (`NODE-XXXXXXXX`) and displays the one-time **HMAC provisioning secret** (save a backup copy if needed).
3. **Connect to `QuakeSetup`:** Accept the Android system prompt to join the **`QuakeSetup`** Wi-Fi network.
4. **Home Wi-Fi:** Select your 2.4 GHz Wi-Fi SSID and enter the password (max 64 characters; open networks allowed). Tap **Continue**.
   - The ESP32 tests the Wi-Fi credentials for up to 15 seconds (`WIFI_PROVISION_CONNECT_TIMEOUT_MS = 15000`) before saving NVS and rebooting.
   - If the password is wrong, the portal returns `wifi_connect_failed` and prompts you to re-enter it without saving partial settings.
5. **Confirmation:** Once the ESP32 reboots, connects to Wi-Fi, syncs NTP, and sends its first MQTT heartbeat, the wizard moves from waiting to **`Pending`** (registered and heartbeating, awaiting operator verification).

---

## 5. Verification & Troubleshooting

- **Status stays `Pending`:** New public nodes start with `verified = FALSE` by design (`D-010`, `000005`). An operator verifies the node after confirming clean heartbeat stability (`45 s` `LTA_WARMUP_TIME_MS` + steady RSSI/latency). Unverified nodes cannot trigger public alerts.
- **`QuakeSetup` not visible / wrong Wi-Fi saved:** Perform a factory reset (erase NVS via `esptool.py erase_flash` and re-flash, or hold the configured reset flow if enabled) so the ESP32 re-enters SoftAP provisioning mode.
- **5 GHz Wi-Fi:** ESP32 only supports **2.4 GHz** Wi-Fi.
