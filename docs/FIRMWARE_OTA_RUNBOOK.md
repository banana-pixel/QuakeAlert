# QuakeAlert Signed HTTPS OTA & Auto-Rollback Runbook

This runbook documents how ESP32 sensor nodes receive **Signed HTTPS Over-the-Air (OTA)** firmware updates without needing a USB connection after the initial `7.1.0` bootstrap.

---

## 1. Overview & Architecture

- **Hosting (`prod` VPS):** Caddy (`deploy/caddy/Caddyfile`) serves `/firmware/*` directly from `/opt/quakealert/deploy/firmware_ota` (mounted read-only at `/srv/firmware`), with `Cache-Control: no-store` on `/manifest.json`.
- **Dual-slot ESP32 OTA:** Uses PlatformIO's default 4 MB partition table (`1,310,720` bytes max per OTA app slot: `app0` / `app1`).
- **One-time USB requirement:** Any node running `<= 7.0.x` must be flashed via USB **once** to install `7.1.2+` (which contains the OTA client in `firmware/src/ota.cpp`, the Cloudflare OTA CA bundle in `firmware/src/ota_ca.h`, and the embedded public key in `firmware/src/ota_pubkey.h`). All subsequent updates happen over Wi-Fi.

---

## 2. One-Time USB Bootstrap (`<= 7.0.x` → `7.1.0`)

On your flashing machine (e.g., `fedora` laptop) with the ESP32 connected via USB:

```bash
cd ~/QuakeAlert26/firmware
git pull
pio run -t upload
pio device monitor
```

Verify on the serial monitor that:
1. Wi-Fi connects and NTP syncs.
2. `MQTT Connected` is printed and the startup status payload reports `"version":"7.1.0"`.

---

## 3. Signing Key Security

- **Public key:** Embedded in `firmware/src/ota_pubkey.h` (`OTA_PUBLIC_KEY_PEM`).
- **Private key (`ota-signing-private.pem`, ECDSA P-256):** Kept **offline** (e.g., in your password manager). Never commit it to git and never store it on the `prod` VPS.

---

## 4. Releasing a New Firmware Update (No USB Required)

### Step 1: Bump Version & Build `.bin`

1. Update `FIRMWARE_VERSION` in `firmware/src/config.h` to a strictly newer SemVer `X.Y.Z` (e.g., `"7.1.1"`).
2. Build the firmware binary:
   ```bash
   cd firmware
   pio run
   ```
   This produces `firmware/.pio/build/esp32dev/firmware.bin`.

### Step 2: Sign Offline

Run `firmware/scripts/sign-ota.sh` with your offline private key:

```bash
./firmware/scripts/sign-ota.sh 7.1.1 \
  firmware/.pio/build/esp32dev/firmware.bin \
  /path/to/ota-signing-private.pem \
  ./ota_out
```

This generates:
- `./ota_out/quakealert-7.1.1.bin`
- `./ota_out/manifest.json` (signed over canonical string `ota|v1|<version>|<size>|<sha256>`)

### Step 3: Upload to `prod` VPS

Copy the `.bin` **first**, then `manifest.json` into `/opt/quakealert/deploy/firmware_ota/` on `prod` so nodes never fetch a manifest pointing to a missing binary:

```bash
scp ./ota_out/quakealert-7.1.1.bin prod:/opt/quakealert/deploy/firmware_ota/
scp ./ota_out/manifest.json prod:/opt/quakealert/deploy/firmware_ota/
```

Verify Caddy serves the manifest:

```bash
curl -fsS https://api.quakealert.web.id/firmware/manifest.json
```

### Step 4: Trigger & Monitor

- **Automatic:** `otaMaintenanceTick()` checks `OTA_MANIFEST_URL` every 24 hours (`OTA_CHECK_INTERVAL_MS = 86400000UL`).
- **Immediate (on-demand):** Publish `"ota"` to `sensor/<STATION_ID>/command` over MQTTS (port `8883`):
  ```bash
  mosquitto_pub -h broker.quakealert.web.id -p 8883 --capath /etc/ssl/certs \
    -u "$MQTT_SERVER_USER" -P "$MQTT_SERVER_PASSWORD" \
    -t "sensor/<STATION_ID>/command" -m "ota"
  ```
- **Status events** published to `sensor/<STATION_ID>/status`:
  - Progress: `ota_downloading`, `ota_rebooting`, `ota_confirmed`
  - Rejected pre-flash: `ota_rejected` (`invalid_url`, `invalid_size`, `invalid_sha256`, `bad_signature`)
  - Failed during flash/download: `ota_failed` (`http_error`, `size_mismatch`, `flash_begin_failed`, `flash_write_failed`, `truncated`, `sha256_mismatch`, `flash_end_failed`)

---

## 5. Safety Guarantees & Auto-Rollback

Implemented in `firmware/src/ota.cpp` and `firmware/src/ota_verify.cpp`:

1. **Pinned TLS & NTP gate:** Uses the pinned OTA root CA bundle (`firmware/src/ota_ca.h`: `ISRG Root X1/X2`, `GTS Root R1/R4`, and `SSL.com Root ECC` for Cloudflare Universal SSL), disables HTTP redirects (`HTTPC_DISABLE_FOLLOW_REDIRECTS`), and skips OTA if `mqttTlsClockReady()` is false.
2. **Seismic-event deferral:** Skips OTA while `eventInProgress || potentialEvent || pendingPrelim.ready || pendingReport.ready`.
3. **Pre-flash validation:** Enforces strict SemVer upgrade (`isNewerSemver`), URL prefix allowlist (`https://api.quakealert.web.id/firmware/`), max size `1,310,720` bytes (`OTA_MAX_IMAGE_SIZE`), valid SHA-256 hex, and ECDSA P-256 signature verification **before** calling `Update.begin`.
4. **Streaming SHA-256 check:** Hashes the downloaded `.bin` chunk-by-chunk and verifies the digest in constant time (`constantTimeHexEqual`) before calling `Update.end(true)`.
5. **120-second boot healthcheck (`OTA_VERIFY_TIMEOUT_MS = 120000UL`):** `verifyRollbackLater()` returns `true` so `initArduino()` does not confirm the image prematurely before `setup()`. After rebooting into `ESP_OTA_IMG_PENDING_VERIFY`, `otaCheckRollbackHealth()` calls `esp_ota_mark_app_valid_cancel_rollback()` only once `WiFi.status() == WL_CONNECTED && mqttClient.connected() && DMPReady`. If the new firmware fails or crashes within 120 seconds, the bootloader calls `esp_ota_mark_app_invalid_rollback_and_reboot()` and reverts to the previous working slot.

---

## 6. End-to-End Verification Checklist (Before Fleet Rollout)

1. Flash `7.1.0` via USB to the admin node (`NODE-7AA8B39A`) and confirm `MQTT Connected`.
2. Build & sign a test `7.1.1` image, upload `.bin` + `manifest.json` to `/opt/quakealert/deploy/firmware_ota/` on `prod`, and verify `curl -fsS https://api.quakealert.web.id/firmware/manifest.json`.
3. Trigger `"ota"` on `sensor/NODE-7AA8B39A/command` and watch serial/MQTT status:
   - `ota_downloading` → `ota_rebooting` → reboot → `ota_confirmed`.
4. Send `"stats"` on `sensor/NODE-7AA8B39A/command` and confirm `"firmware":"7.1.1"`.
5. **Negative test:** Re-send `"ota"` and confirm the node logs `OTA: up to date (current=7.1.1, manifest=7.1.1)` without reflashing.
