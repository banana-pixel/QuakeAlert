// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Configuration
 * Constants, pin definitions, and compile-time settings.
 */

#ifndef CONFIG_H
#define CONFIG_H

#include <Arduino.h>

// ========================================
// 1. SYSTEM CONFIGURATION
// ========================================
#define WDT_TIMEOUT 30
#define FIRMWARE_VERSION "7.2.0"

#define BOOT_SETTLING_TIME_MS 15000
#define MAX_FRAGMENTATION_PERCENT 50.0f

// ========================================
// 2. RTOS / TASK CONFIGURATION
// ========================================
#define SENSOR_TASK_STACK_SIZE 10000
#define SENSOR_TASK_PRIORITY 1
#define SENSOR_TASK_CORE 0

// Increased from 8192 to 12288 to handle 2KB JSON allocations inside MQTT network code
#define NETWORK_MAINTENANCE_TASK_STACK_SIZE 12288
#define NETWORK_MAINTENANCE_TASK_PRIORITY 1
#define NETWORK_MAINTENANCE_TASK_CORE 1

#define NETWORK_MAINTENANCE_INTERVAL_MS 250
#define NETWORK_RECOVERY_DELAY_MS 1000

// ========================================
// 3. MQTT CONFIGURATION
// ========================================
#define CUSTOM_MQTT_KEEPALIVE 15
// Contract-first topics (contracts/mqtt/*.schema.json): pola sensor/<station_id>/...
// dibangun runtime dari StationID. Suffix statis di bawah ini digabung di mqtt.cpp.
#define MQTT_TOPIC_PREFIX      "sensor/"
#define MQTT_TOPIC_SUFFIX_TRIGGER   "/trigger"
#define MQTT_TOPIC_SUFFIX_HEARTBEAT "/heartbeat"
#define MQTT_TOPIC_SUFFIX_STATUS    "/status"
#define MQTT_TOPIC_SUFFIX_COMMAND   "/command"
// Panjang maksimum topik penuh: "sensor/" + node_id(<=32) + "/heartbeat" + NUL.
#define MQTT_TOPIC_BUFFER_SIZE 64
#define MQTT_CLIENT_ID_PREFIX "ESP32-Seismo-"
// Tidak ada konstanta QoS lagi, dan itu bukan kelalaian: PubSubClient hanya
// mengirim QoS 0, tidak menyimpan state PUBACK, dan tidak pernah mengirim ulang.
// MQTT_TRIGGER_QOS 1 dan MQTT_HEARTBEAT_QOS 1 yang dulu ada di sini adalah klaim
// at-least-once yang tidak ditegakkan oleh siapa pun — sebuah angka yang membuat
// pembaca percaya broker menjamin sesuatu yang tidak dijaminnya. Ketahanan
// trigger datang dari retry di handleAlerts() ditambah obs_seq+phase yang
// membuat retry itu aman dideduplikasi server; heartbeat yang hilang cukup
// digantikan heartbeat berikutnya.
#define HMAC_HEX_LENGTH 64
#define HMAC_KEY_MAX_LEN 128
// Cukup untuk string kanonik v2 pada nilai TERBURUK (node_id 15 char, phase
// PRELIM, obs_seq int64 maksimum, attempt_no 255, pga 2000.0000, dur_ms 60000,
// tiga timestamp 13 digit) = 106 byte + NUL. Batas itu diuji, bukan
// diperkirakan: lihat test/canonical_host_test.cpp.
#define CANONICAL_BUFFER_SIZE 160

// Trigger payload v2 (contracts/mqtt/trigger.schema.json):
// {proto_ver,node_id,phase,obs_seq,attempt_no,pga,dur_ms,onset_ts,detrigger_ts,
//  ts,signature} — sebelas field, salah satunya signature 64 char, jadi 256
// tidak lagi cukup untuk pool maupun buffer serialisasi.
#define MQTT_TRIGGER_JSON_CAPACITY 512
#define MQTT_TRIGGER_BUFFER_SIZE   512
// NVS key untuk HMAC secret per-node (di-set saat provisioning).
#define NVS_KEY_HMAC "hmac_key"
// NVS key konfigurasi broker per-node (handoff wizard "Add a Sensor" lewat
// portal /config). Absen di NVS = pakai nilai bawaan secrets.h saat boot.
#define NVS_KEY_MQTT_BROKER "mqtt_broker"
#define NVS_KEY_MQTT_PORT   "mqtt_port"
#define NVS_KEY_MQTT_TLS    "mqtt_tls"
#define NVS_KEY_MQTT_USER   "mqtt_user"
#define NVS_KEY_MQTT_PASS   "mqtt_pass"
// Ruang untuk hostname broker terpanjang yang masuk akal (mis. broker.quakealert.web.id).
#define MQTT_BROKER_BUFFER_SIZE 128
#define MQTT_USER_BUFFER_SIZE   40
#define MQTT_PASS_BUFFER_SIZE   72

// ========================================
// 3b. SIGNED HTTPS OTA & ROLLBACK
// ========================================
#define OTA_MANIFEST_URL       "https://api.quakealert.web.id/firmware/manifest.json"
#define OTA_ALLOWED_URL_PREFIX "https://api.quakealert.web.id/firmware/"
#define OTA_CHECK_INTERVAL_MS  86400000UL
#define OTA_VERIFY_TIMEOUT_MS  120000UL
#define OTA_MAX_IMAGE_SIZE     1310720UL
#define OTA_HTTP_TIMEOUT_MS    15000


// ========================================
// 4. DETECTION CONFIGURATION (STA/LTA)
// ========================================
// STA/LTA: Short-Term/Long-Term Average ratio algorithm.
//   STA tracks instantaneous shaking energy (fast window).
//   LTA tracks the ambient noise floor    (slow window).
//   A spike in STA/LTA reliably identifies a seismic onset,
//   adapting automatically to local background noise level.
//
// EMA Baseline: A very slow EMA tracks the combined gravity + DC offset so
//   that the corrected magnitude used by STA/LTA is gravity-free.
//   BASELINE_ALPHA must be very small — too large and it tracks real shaking.
//
// STA alpha  controls the speed of the short-term detector:
//   larger alpha = faster response, noisier; smaller = smoother, slower.
// LTA alpha  controls the speed of the noise-floor estimate:
//   smaller alpha = more stable floor; too small = slow to adapt after re-siting.
#define BASELINE_ALPHA           0.005f            // EMA baseline: ~200 sample time-constant
#define STA_ALPHA                (1.0f / 50.0f)    // STA window: ~0.5 s at 100 Hz
#define LTA_ALPHA                (1.0f / 2000.0f)  // LTA window: ~20 s at 100 Hz
#define MIN_LTA_CLAMP            0.5f              // Minimum LTA (gal) to prevent divide-by-zero
#define STA_LTA_TRIGGER_RATIO    4.0f              // STA/LTA ratio to open event
#define STA_LTA_DETRIGGER_RATIO  1.5f              // STA/LTA ratio to close event
#define MIN_STA_THRESHOLD_GAL    1.5f              // Minimum STA (gal) — suppresses noise triggers
#define CONFIRMATION_DURATION_MS 300               // ms STA/LTA must stay triggered before confirming
#define PRELIM_WINDOW_MS         2000              // ms peak window for PRELIM, measured from confirmation (D-046; was 1000 D-039)
#define MAX_EVENT_DURATION_MS    60000             // Maximum event duration cap (ms)
#define EVENT_COOLDOWN_PERIOD_MS 60000             // Minimum gap between reported events (ms)
#define LTA_WARMUP_TIME_MS       45000             // Boot time before detection activates (ms)
#define BANDPASS_FILTER_ENABLED  true              // 0.5-10 Hz 2nd-order Butterworth bandpass @ 100 Hz
// C-3 note: ElectronicCats MPU6050::dmpGetLinearAccel() subtracts gravity*8192
// assuming ±2g DMP FIFO scaling, while initMPU() sets FS_4 (±4g). Verify actual
// DMP FIFO 1g rest magnitude in serial boot logs and adjust if needed.
#define DMP_FIFO_LSB_PER_G       8192.0f
#define DATA_RATIO               (980.665f / DMP_FIFO_LSB_PER_G) // 1g = 980.665 gal

// ========================================
// 5. TIMING & STABILITY
// ========================================
#define HTTP_TIMEOUT_MS 3000
#define WIFI_PROVISION_CONNECT_TIMEOUT_MS 15000  // /config: batas uji kredensial sebelum ditolak
#define MPU_ERROR_THRESHOLD_NOTIF 25
#define MPU_INT_SILENCE_TIMEOUT_COUNT 5          // 5 x 1s semaphore timeouts -> mark DMPReady=false & reinit
#define MPU_REINIT_INTERVAL_MS 30000             // FW-001: jeda retry initMPU saat sensor gagal
#define WIFI_RECONNECT_INTERVAL_MS 30000
#define MQTT_RECONNECT_INTERVAL_MS 5000
#define NTP_SYNC_INTERVAL_MS 3600000
#define NTP_RETRY_INTERVAL_MS 60000
#define LOCATION_RETRY_INTERVAL_MS 60000

// Retry trigger publish saat MQTT/NTP belum siap (lihat handleAlerts).
// Backoff tetap 5 dtk antar percobaan; serah setelah batas percobaan ATAU
// usia laporan lewat batas — selalu dengan log ERROR, tidak pernah diam-diam.
#define TRIGGER_RETRY_BACKOFF_MS 5000UL
#define TRIGGER_MAX_ATTEMPTS 36UL
#define TRIGGER_MAX_AGE_MS 300000UL
#define HEARTBEAT_INTERVAL_MS 60000

// ========================================
// 6. JSON / BUFFER SIZING
// ========================================
#define MQTT_ALERT_JSON_CAPACITY    512
#define MQTT_REPORT_JSON_CAPACITY   768
#define MQTT_STATUS_JSON_CAPACITY   1024
#define MQTT_HEARTBEAT_JSON_CAPACITY 512
#define MQTT_REPORT_BUFFER_SIZE     1024
#define MQTT_STATUS_BUFFER_SIZE     1024
#define MQTT_ALERT_BUFFER_SIZE      512
#define MQTT_HEARTBEAT_BUFFER_SIZE  512
#define LOCATION_TEXT_BUFFER_SIZE   96
#define STATION_ID_BUFFER_SIZE      16
#define TIME_TEXT_BUFFER_SIZE       32

// ========================================
// 7. HARDWARE PINS
// ========================================
#define LED_BUILTIN_PIN 2
#define INTERRUPT_PIN 15
#define SDA_PIN 21
#define SCL_PIN 22

// ========================================
// 8. PROVISIONING SOFTAP (WPA2-PSK)
// ========================================
// Must stay synchronized with NodeLink.NODE_AP_SSID / NODE_AP_PASSPHRASE in Android.
// Custom private builds can override the passphrase via SECRET_SOFTAP_PASS in secrets.h.
#define SOFTAP_SSID          "QuakeSetup"
#define SOFTAP_DEFAULT_PASS  "QuakeAlertSetup26"
#define SOFTAP_MIN_PASS_LEN  8
#define SOFTAP_MAX_PASS_LEN  63

#endif  // CONFIG_H