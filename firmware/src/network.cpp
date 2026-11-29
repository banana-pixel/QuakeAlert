// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Network & Location Implementation
 *
 * Provisioning (SoftAP "QuakeSetup"):
 *   - POST /config menerima {ssid, password, lat, lon, hmac_key} plus handoff
 *     wizard "Add a Sensor": {station_id, mqtt_broker, mqtt_port, mqtt_tls}.
 *     Semuanya persisten ke NVS (Preferences); station_id divalidasi ketat.
 *   - GET /scan mengembalikan daftar SSID terlihat.
 *   - Node reboot sendiri setelah /config sukses (rebootRequestReceived).
 *
 * Lokasi:
 *   - HTML5 navigator.geolocation pada portal + BeaconDB BSSID triangulation,
 *     dengan IP-geolocation (HTTPClient) hanya sebagai fallback kota.
 *   - Koordinat disimpan penuh di NVS dan memori; payload MQTT dimasking
 *     2 desimal (~1.1 km anonymity box).
 */

#include "network.h"
#include "config.h"
#include "state.h"
#include "utils.h"
#include "mqtt.h"

#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <esp_task_wdt.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <HTTPClient.h>
#include "secrets.h"

// ============================================================
// Internal helpers (anonymous namespace — translation-unit scope)
// ============================================================
namespace {

// ------------------------------------------------------------------
// Coordinate masking
// Truncates a coordinate to 2 decimal places using pure arithmetic
// (no heap allocation).  Equivalent to String(coord, 2).toFloat()
// but avoids the Arduino String allocator entirely.
//   e.g.  -6.83312f  →  -6.83f
//          106.78901f →  106.79f
// ------------------------------------------------------------------
float maskCoord(float coord) {
    return roundf(coord * 100.0f) / 100.0f;
}

// ------------------------------------------------------------------
// Validasi station_id dari portal (sisi firmware dari migrasi 000005):
// NODE- + 8 hex kapital, panjang tepat 13 — pola yang sama dengan
// stationIDPattern server (internal/api/api.go). Pemeriksaan manual,
// bukan <regex>: polanya sederhana dan menghindari menarik library
// regex besar ke dalam image firmware.
// ------------------------------------------------------------------
bool isValidStationId(const char* id) {
    if (id == nullptr || strlen(id) != 13) return false;
    if (strncmp(id, "NODE-", 5) != 0) return false;
    for (size_t i = 5; i < 13; ++i) {
        const char c = id[i];
        const bool hexUpper = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
        if (!hexUpper) return false;
    }
    return true;
}

// ------------------------------------------------------------------
// Validasi hmac_key dari portal (FW-005): tepat 64 karakter hex (32 byte).
// ------------------------------------------------------------------
bool isValidHmacKey(const char* key) {
    if (key == nullptr || strlen(key) != HMAC_HEX_LENGTH) return false;
    for (size_t i = 0; i < HMAC_HEX_LENGTH; ++i) {
        const char c = key[i];
        const bool isHex = (c >= '0' && c <= '9') ||
                           (c >= 'a' && c <= 'f') ||
                           (c >= 'A' && c <= 'F');
        if (!isHex) return false;
    }
    return true;
}

// ------------------------------------------------------------------
// Thread-safe location state writers
// ------------------------------------------------------------------
void setLocationCoordinates(float latitude, float longitude) {
    if (stateMutex != nullptr) {
        xSemaphoreTake(stateMutex, portMAX_DELAY);
    }

    stationLat = latitude;
    stationLon = longitude;

    if (stateMutex != nullptr) {
        xSemaphoreGive(stateMutex);
    }
}

void setLocationTextAndCoordinates(const char* lokasi,
                                   float latitude,
                                   float longitude) {
    setLokasiAlat(lokasi);
    setLocationCoordinates(latitude, longitude);

    if (stateMutex != nullptr) {
        xSemaphoreTake(stateMutex, portMAX_DELAY);
        locationResolved = true;
        xSemaphoreGive(stateMutex);
    } else {
        locationResolved = true;
    }
}

void clearLocationCoordinates() {
    setLocationCoordinates(0.0f, 0.0f);
}

}  // namespace

// ============================================================
// initWifi — ESPAsyncWebServer custom portal
// ============================================================
bool isProvisioningMode = false;
WebServer* configServer = nullptr;

namespace {

bool wifiEventsRegistered = false;

void registerWifiEventHandlers() {
    if (wifiEventsRegistered) return;
    wifiEventsRegistered = true;
    WiFi.onEvent([](WiFiEvent_t event, WiFiEventInfo_t info) {
        switch (event) {
            case ARDUINO_EVENT_WIFI_STA_GOT_IP:
                Serial.printf("WiFi Connected! IP=%s RSSI=%d dBm Ch=%d BSSID=%s\n",
                              WiFi.localIP().toString().c_str(),
                              WiFi.RSSI(),
                              WiFi.channel(),
                              WiFi.BSSIDstr().c_str());
                break;
            case ARDUINO_EVENT_WIFI_STA_DISCONNECTED:
                Serial.printf("WiFi STA disconnected (reason=%u)\n",
                              static_cast<unsigned>(info.wifi_sta_disconnected.reason));
                break;
            default:
                break;
        }
    });
}

void configureStaForStrongestAp() {
    WiFi.setScanMethod(WIFI_ALL_CHANNEL_SCAN);
    WiFi.setSortMethod(WIFI_CONNECT_AP_BY_SIGNAL);
    WiFi.setSleep(false);
}

}  // namespace

void printWifiScanSummary() {
    Serial.println("Scanning 2.4GHz WiFi APs...");
    const wifi_mode_t prevMode = WiFi.getMode();
    if (prevMode == WIFI_AP) {
        WiFi.mode(WIFI_AP_STA);
    } else if (prevMode == WIFI_OFF) {
        WiFi.mode(WIFI_STA);
    }
    const int n = WiFi.scanNetworks(false, true);
    if (n <= 0) {
        Serial.printf("WiFi scan returned %d\n", n);
    } else {
        Serial.printf("WiFi scan found %d AP(s):\n", n);
        for (int i = 0; i < n; ++i) {
            Serial.printf("  [%d] ssid='%s' rssi=%d ch=%d bssid=%s enc=%d\n",
                          i,
                          WiFi.SSID(i).c_str(),
                          WiFi.RSSI(i),
                          WiFi.channel(i),
                          WiFi.BSSIDstr(i).c_str(),
                          static_cast<int>(WiFi.encryptionType(i)));
        }
    }
    WiFi.scanDelete();
    if (prevMode == WIFI_AP) {
        WiFi.mode(WIFI_AP);
    }
}

void resetWifiCredentialsOnly() {
    Serial.println("Clearing saved WiFi SSID/password ONLY (preserving node identity)...");
    Preferences prefs;
    prefs.begin("quake-app", false);
    prefs.remove("ssid");
    prefs.remove("password");
    prefs.end();

    WiFi.disconnect(true, true);
    Serial.printf("WiFi cleared; Station ID %s preserved. Restarting...\n", StationID);
    Serial.flush();
    delay(500);
    ESP.restart();
}

void initWifi() {
    registerWifiEventHandlers();

    Preferences prefs;
    prefs.begin("quake-app", false);
    String ssid = prefs.getString("ssid", "");
    String pass = prefs.getString("password", "");
    prefs.end();

    if (ssid.length() > 0) {
        Serial.printf("Saved WiFi credentials found (SSID='%s'). Starting in STATION mode.\n",
                      ssid.c_str());
        WiFi.mode(WIFI_STA);
        configureStaForStrongestAp();
        WiFi.begin(ssid.c_str(), pass.c_str());
        return;
    }

    Serial.println("No WiFi credentials found. Starting in AP mode for provisioning.");
    WiFi.mode(WIFI_AP);
    WiFi.softAP("QuakeSetup");
    isProvisioningMode = true;

    configServer = new WebServer(80);

    // Lightweight Wi-Fi-only HTML page so reconfiguring SSID via browser preserves
    // the node's existing station_id and hmac_key (the Android Add-Sensor wizard
    // provisions a fresh station_id via /nodes/provision).
    configServer->on("/", HTTP_GET, []() {
        char html[1900];
        snprintf(
            html, sizeof(html),
            "<!doctype html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
            "<title>QuakeSetup Wi-Fi</title>"
            "<style>body{font-family:sans-serif;max-width:420px;margin:24px auto;padding:0 16px}"
            "input,select,button{width:100%%;padding:10px;margin:6px 0;box-sizing:border-box}"
            "button{cursor:pointer}</style></head><body>"
            "<h3>QuakeAlert Sensor Wi-Fi Setup</h3>"
            "<p>Station ID: <b>%s</b> (tetap terjaga)</p>"
            "<button type='button' onclick='scan()'>Scan Wi-Fi 2.4GHz</button>"
            "<select id='list' onchange=\"document.getElementById('s').value=this.value\"><option value=''>-- Pilih SSID --</option></select>"
            "<input id='s' placeholder='SSID Wi-Fi (2.4 GHz WPA2)'>"
            "<input id='p' type='password' placeholder='Password Wi-Fi'>"
            "<button type='button' onclick='save()'>Simpan Wi-Fi &amp; Reboot</button>"
            "<pre id='m'></pre><script>"
            "function scan(){document.getElementById('m').textContent='Scanning...';"
            "fetch('/scan').then(r=>r.json()).then(a=>{var l=document.getElementById('list');"
            "l.innerHTML='<option value=\"\">-- Pilih SSID --</option>';"
            "a.forEach(x=>{var o=document.createElement('option');o.value=o.textContent=x;l.appendChild(o);});"
            "document.getElementById('m').textContent='Ditemukan '+a.length+' jaringan.';"
            "}).catch(e=>document.getElementById('m').textContent='Scan gagal: '+e);}"
            "function save(){document.getElementById('m').textContent='Menguji koneksi Wi-Fi...';"
            "fetch('/config',{method:'POST',headers:{'Content-Type':'application/json'},"
            "body:JSON.stringify({ssid:document.getElementById('s').value,password:document.getElementById('p').value})})"
            ".then(r=>r.json()).then(d=>{document.getElementById('m').textContent=JSON.stringify(d);})"
            ".catch(e=>document.getElementById('m').textContent='Koneksi ke portal terputus ('+e+'). Ini wajar saat ESP32 pindah channel Wi-Fi atau reboot. Cek lampu LED sensor (mati=terhubung Wi-Fi, berkedip/portal muncul lagi=gagal).');}"
            "</script></body></html>",
            StationID);
        configServer->send(200, "text/html", html);
    });
    
    configServer->on("/config", HTTP_POST, []() {
        if (configServer->hasArg("plain")) {
            String body = configServer->arg("plain");
            DynamicJsonDocument doc(1024);
            DeserializationError err = deserializeJson(doc, body);
            if (!err) {
                // Validasi station_id dan hmac_key (FW-005) SEBELUM uji Wi-Fi
                // maupun penulisan NVS, agar payload invalid ditolak atomik (400).
                const char* sentStationId = nullptr;
                if (doc["station_id"].is<const char*>()) {
                    const char* sid = doc["station_id"] | "";
                    if (!isValidStationId(sid)) {
                        Serial.printf("Rejected /config: bad station_id '%s'\n", sid);
                        configServer->send(400, "application/json",
                                           "{\"status\":\"error\",\"message\":\"invalid_station_id\"}");
                        return;
                    }
                    sentStationId = sid;
                }

                const char* hmacKey = doc["hmac_key"] | "";
                if (hmacKey[0] != '\0' && !isValidHmacKey(hmacKey)) {
                    Serial.println("Rejected /config: invalid_hmac_key");
                    configServer->send(400, "application/json",
                                       "{\"status\":\"error\",\"message\":\"invalid_hmac_key\"}");
                    return;
                }

                // Uji kredensial SEBELUM menyimpan apa pun: password salah yang
                // lolos akan melahirkan node bisu — tersimpan, reboot, lalu gagal
                // connect dalam diam tanpa portal untuk memperbaikinya. AP_STA
                // dipakai agar portal tetap hidup selama uji berjalan.
                const char* testSsid = doc["ssid"] | "";
                const char* testPass = doc["password"] | "";
                Serial.printf("/config: testing WiFi '%s' ...\n", testSsid);
                WiFi.mode(WIFI_AP_STA);
                configureStaForStrongestAp();
                WiFi.begin(testSsid, testPass);

                const uint32_t startMs = millis();
                wl_status_t status = WiFi.status();
                while ((status = WiFi.status()) != WL_CONNECTED &&
                       millis() - startMs < WIFI_PROVISION_CONNECT_TIMEOUT_MS) {
                    delay(250);
                }
                if (status != WL_CONNECTED) {
                    WiFi.disconnect(false, true);  // buang kredensial salah dari STA
                    WiFi.mode(WIFI_AP);            // kembali murni portal
                    Serial.println("/config rejected: wifi_connect_failed");
                    configServer->send(400, "application/json",
                                       "{\"status\":\"error\",\"message\":\"wifi_connect_failed\"}");
                    return;
                }
                Serial.println("/config: WiFi test OK.");

                Preferences p;
                p.begin("quake-app", false);
                p.putString("ssid", doc["ssid"] | "");
                p.putString("password", doc["password"] | "");

                float lat = doc["lat"] | 0.0f;
                float lon = doc["lon"] | 0.0f;
                if (lat != 0.0f || lon != 0.0f) {
                    p.putFloat("lat", lat);
                    p.putFloat("lon", lon);
                }

                // HMAC secret per-node (contracts/mqtt + ADR-0003). Disimpan di
                // NVS key NVS_KEY_HMAC; dipakai publishTrigger untuk menandatangani
                // payload byte-identik dengan server Go. Hanya di-set bila dikirim
                // saat provisioning agar tidak menimpa key yang sudah ada.
                if (hmacKey[0] != '\0') {
                    p.putString(NVS_KEY_HMAC, hmacKey);
                    Serial.println("HMAC key provisioned to NVS.");
                }

                if (sentStationId != nullptr) {
                    p.putString("station_id", sentStationId);
                }

                // Broker dioverride per-node dengan jawaban provisioning; field
                // yang absen mempertahankan nilai lama / fallback secrets.h.
                if (doc["mqtt_broker"].is<const char*>()) {
                    char broker[MQTT_BROKER_BUFFER_SIZE];
                    strlcpy(broker, doc["mqtt_broker"] | "", sizeof(broker));
                    if (broker[0] != '\0') {
                        p.putString(NVS_KEY_MQTT_BROKER, broker);
                    }
                }
                if (doc["mqtt_port"].is<int>()) {
                    const int port = doc["mqtt_port"] | 0;
                    if (port > 0 && port <= 65535) {
                        p.putInt(NVS_KEY_MQTT_PORT, port);
                    }
                }
                if (doc["mqtt_tls"].is<bool>()) {
                    p.putBool(NVS_KEY_MQTT_TLS, doc["mqtt_tls"] | true);
                }

                // Identitas efektif dikirim balik: wizard tidak perlu menebak
                // apakah node memakai ID dari server atau ID hasil generate
                // boot pertama (assignStationId sudah jalan sebelum portal ini).
                char effectiveId[STATION_ID_BUFFER_SIZE];
                if (sentStationId != nullptr) {
                    strlcpy(effectiveId, sentStationId, sizeof(effectiveId));
                } else {
                    p.getString("station_id", effectiveId, sizeof(effectiveId));
                }
                p.end();

                char response[80];
                snprintf(response, sizeof(response),
                         "{\"status\":\"success\",\"station_id\":\"%s\"}", effectiveId);
                configServer->send(200, "application/json", response);
                delay(300);
                Serial.printf("Config saved via /config API. Station ID: %s\n", effectiveId);
                extern volatile bool rebootRequestReceived;
                rebootRequestReceived = true;
            } else {
                configServer->send(400, "application/json", "{\"status\":\"error\"}");
                Serial.printf("Failed to parse config JSON: %s\n", err.c_str());
            }
        } else {
            configServer->send(400, "application/json", "{\"status\":\"error\"}");
        }
    });

    configServer->on("/scan", HTTP_GET, []() {
        Serial.println("Starting WiFi scan...");
        WiFi.mode(WIFI_AP_STA);
        int n = WiFi.scanNetworks();
        DynamicJsonDocument doc(2048);
        JsonArray array = doc.to<JsonArray>();
        
        if (n > 0) {
            for (int i = 0; i < n; ++i) {
                String currentSSID = WiFi.SSID(i);
                if (currentSSID.length() > 0) {
                    bool duplicate = false;
                    for (JsonVariant v : array) {
                        if (v.as<String>() == currentSSID) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (!duplicate && currentSSID != "QuakeSetup") {
                        array.add(currentSSID);
                    }
                }
            }
        }
        
        String jsonString;
        serializeJson(doc, jsonString);
        configServer->send(200, "application/json", jsonString);
        WiFi.scanDelete();
        WiFi.mode(WIFI_AP);
        Serial.println("WiFi scan complete & results sent.");
    });

    configServer->begin();
    Serial.println("Synchronous WebServer started successfully (tcp_alloc core-lock safe)");
}

void handleProvisioningLoop() {
    if (isProvisioningMode && configServer != nullptr) {
        configServer->handleClient();
    }
}

// ============================================================
// maintainWifiConnection
// ============================================================
bool maintainWifiConnection() {
    extern bool isProvisioningMode;
    if (isProvisioningMode) {
        // We are waiting for the API injection; skip connection maintenance logs
        return false;
    }

    if (WiFi.status() == WL_CONNECTED) {
        if (wifiFailCount > 0) {
            Serial.println("WiFi Recovered!");
            wifiFailCount    = 0;
            lastNtpAttempt   = 0;
        }
        return true;
    }

    if (millis() - lastWifiCheck < WIFI_RECONNECT_INTERVAL_MS) {
        return false;
    }

    lastWifiCheck = millis();
    wifiFailCount++;

    Serial.printf("WiFi Lost. Attempt %lu\n",
                  static_cast<unsigned long>(wifiFailCount));

    if (wifiFailCount <= 3) {
        WiFi.reconnect();
    } else {
        Serial.println("WiFi Hard Reset...");
        WiFi.disconnect(false, true);
        vTaskDelay(pdMS_TO_TICKS(NETWORK_RECOVERY_DELAY_MS));
        
        // Use custom preferences connection string to safely hard reset without
        // relying strictly on the active WiFi struct cache.
        Preferences p;
        p.begin("quake-app", true);
        String s = p.getString("ssid", "");
        String pw = p.getString("password", "");
        p.end();
        if (s.length() > 0) {
            WiFi.mode(WIFI_STA);
            configureStaForStrongestAp();
            WiFi.begin(s.c_str(), pw.c_str());
        } else {
            WiFi.reconnect();
        }
    }

    setLocationStatusWifiDisconnected();
    clearLocationCoordinates();
    return false;
}

// ============================================================
// checkNtpSync
// ============================================================
void checkNtpSync() {
    if (WiFi.status() != WL_CONNECTED) {
        setNtpSyncStatus(false);
        return;
    }

    const unsigned long now = millis();

    // Epoch menurut jam LAMA, dibaca sebelum status sinkron dilepas: inilah satu-
    // satunya pembanding yang membuat clock_offset_ms dapat diukur. 0 berarti node
    // belum pernah sinkron, dan sinkronisasi pertama memang tidak punya koreksi
    // untuk dilaporkan — heartbeat menghilangkan field-nya, bukan mengirim 0.
    const int64_t beforeEpoch = getEpochMillis();
    const unsigned long beforeMillis = millis();

    if (isNtpSynced) {
        if (now - lastNtpSync > NTP_SYNC_INTERVAL_MS) {
            setNtpSyncStatus(false);
        } else {
            return;
        }
    }

    if (lastNtpAttempt != 0 && (now - lastNtpAttempt < NTP_RETRY_INTERVAL_MS)) {
        return;
    }

    lastNtpAttempt = now;
    Serial.println("Performing NTP Sync...");

    configTime(gmtOffset_sec, daylightOffset_sec, ntpServer);

    struct tm timeinfo;
    if (getLocalTime(&timeinfo, 2000)) {
        setNtpSyncStatus(true);
        lastNtpSync = now;
        if (beforeEpoch > 0) {
            const int64_t afterEpoch = getEpochMillis();
            // Yang diukur adalah selisih terhadap ke mana jam LAMA akan menunjuk
            // sekarang, bukan terhadap nilainya saat dibaca — waktu berjalan selama
            // konfigurasi NTP, dan mengabaikannya akan melaporkan durasi sinkronisasi
            // sebagai drift jam.
            const int64_t expected = beforeEpoch + static_cast<int64_t>(millis() - beforeMillis);
            setClockOffsetMs(afterEpoch - expected);
        }
        Serial.println("NTP Synced Successfully");
    } else {
        setNtpSyncStatus(false);
        Serial.println("NTP Sync Failed - Retrying later");
    }
}

// ============================================================
// resolveLocationFromIP — IP-based fallback (city-level, ~1-5 km)
//
// Used when WiFi BSSID triangulation returns no results (e.g. the local
// area has not yet been crowdsourced into BeaconDB).  For a fixed seismic
// sensor, city-level accuracy is perfectly acceptable.
// Returns true on success and saves coordinates to NVS.
// ============================================================
static bool resolveLocationFromIP(Preferences& prefs, float& lat, float& lon) {
    HTTPClient http;
    // https://ipinfo.io/json — completely free, no key required, rate limit 50k/month
    http.begin("https://ipinfo.io/json");
    http.setTimeout(HTTP_TIMEOUT_MS);  // FW-003/004: batasi tiap upaya jaringan
    http.addHeader("Accept", "application/json");

    Serial.println("BSSID triangulation failed. Falling back to IP geolocation...");
    int code = http.GET();

    if (code == 200) {
        String body = http.getString();
        DynamicJsonDocument resp(1024);
        if (!deserializeJson(resp, body)) {
            // ipinfo returns "loc" as "lat,lng" string, e.g. "-6.2146,106.8451"
            const char* locStr = resp["loc"];
            if (locStr != nullptr) {
                char buf[32];
                strncpy(buf, locStr, sizeof(buf) - 1);
                buf[sizeof(buf) - 1] = '\0';

                char* comma = strchr(buf, ',');
                if (comma != nullptr) {
                    *comma = '\0';
                    lat = strtof(buf,     nullptr);
                    lon = strtof(comma+1, nullptr);

                    prefs.putFloat("lat", lat);
                    prefs.putFloat("lon", lon);

                    Serial.printf("IP Geolocation Successful: %.6f, %.6f\n", lat, lon);
                    http.end();
                    return true;
                }
            }
        }
    }

    Serial.printf("IP Geolocation failed: HTTP %d\n", code);
    http.end();
    return false;
}

// ============================================================
// refreshLocation — Two-stage Auto-Geolocation
//
// Stage 1: BeaconDB BSSID triangulation (precise, no key needed).
//          Falls through to Stage 2 if the region has no coverage yet.
// Stage 2: ipinfo.io IP geolocation (city-level, always works).
// Coordinates are cached to NVS so neither API is hit again until
// the device is factory-reset.
// ============================================================
bool refreshLocation() {
    Preferences prefs;
    prefs.begin("quake-app", false);

    float lat = prefs.getFloat("lat", 0.0f);
    float lon = prefs.getFloat("lon", 0.0f);

    // Use cached NVS coordinates to avoid spamming remote APIs
    if (lat != 0.0f && lon != 0.0f) {
        setLocationTextAndCoordinates("Community Node", lat, lon);
        Serial.printf("Location loaded from NVS cache: %.6f, %.6f\n", lat, lon);
        prefs.end();
        return true;
    }

    // ---- Pembatas laju tahap jaringan (FW-003) ----
    // refreshLocation() dipanggil setiap NETWORK_MAINTENANCE_INTERVAL_MS
    // (250 ms) selama locationResolved false. Tanpa pembatas, setiap iterasi
    // melakukan WiFi.scanNetworks + HTTPS — ~4 Hz spam ke BeaconDB dan
    // ipinfo.io yang juga menahan tugas pemeliharaan Wi-Fi/NTP.
    // lastLocRetry == 0 berarti upaya jaringan pertama sejak boot: langsung
    // jalan (perilaku lama); sesudahnya dibatasi LOCATION_RETRY_INTERVAL_MS.
    // Pengurangan unsigned aman terhadap millis() wrap. Cache NVS di atas
    // sengaja tidak dibatasi (murah, <1 ms, tanpa I/O jaringan) sehingga
    // boot/reconnect dengan cache tetap pulih seketika seperti sebelumnya.
    // lastLocRetry hanya dibaca/ditulis di jalur ini (satu task), jadi tidak
    // ada pola berbagi-antar-task baru (lih. FW-002).
    const unsigned long now = millis();
    if (lastLocRetry != 0 && now - lastLocRetry < LOCATION_RETRY_INTERVAL_MS) {
        prefs.end();
        return false;
    }
    lastLocRetry = now;

    // ---- Stage 1: BSSID Triangulation via BeaconDB ----
    Serial.println("No location in NVS. Scanning WiFi for BSSID triangulation...");
    int numNetworks = WiFi.scanNetworks(false, true);

    if (numNetworks >= 2) {
        DynamicJsonDocument doc(4096);
        doc["considerIp"] = false;
        JsonArray aps = doc.createNestedArray("wifiAccessPoints");

        int maxNets = (numNetworks > 15) ? 15 : numNetworks;
        for (int i = 0; i < maxNets; i++) {
            JsonObject ap = aps.createNestedObject();
            ap["macAddress"]    = WiFi.BSSIDstr(i);
            ap["signalStrength"] = WiFi.RSSI(i);
        }
        WiFi.scanDelete();

        String payload;
        serializeJson(doc, payload);

        HTTPClient http;
        http.begin("https://beacondb.net/v1/geolocate");
        http.setTimeout(HTTP_TIMEOUT_MS);  // FW-003/004: batasi tiap upaya jaringan
        http.addHeader("Content-Type", "application/json");

        Serial.println("Requesting coordinates from BeaconDB...");
        int code = http.POST(payload);

        if (code == 200) {
            String body = http.getString();
            DynamicJsonDocument resp(1024);
            if (!deserializeJson(resp, body)) {
                lat = resp["location"]["lat"];
                lon = resp["location"]["lng"];

                if (lat != 0.0f && lon != 0.0f) {
                    prefs.putFloat("lat", lat);
                    prefs.putFloat("lon", lon);
                    setLocationTextAndCoordinates("Community Node", lat, lon);
                    Serial.printf("BeaconDB Geolocation OK: %.6f, %.6f\n", lat, lon);
                    prefs.end();
                    http.end();
                    return true;
                }
            }
        } else {
            Serial.printf("BeaconDB API returned %d (no local coverage, trying IP fallback)\n", code);
        }
        http.end();
    } else {
        WiFi.scanDelete();
        Serial.println("Not enough nearby networks for BSSID triangulation.");
    }

    // ---- Stage 2: IP-based fallback via ipinfo.io ----
    if (resolveLocationFromIP(prefs, lat, lon)) {
        setLocationTextAndCoordinates("Community Node", lat, lon);
        prefs.end();
        return true;
    }

    setLocationStatusUnknown();
    prefs.end();
    return false;
}

// ============================================================
// networkMaintenanceTask — pinned to Core 1
// ============================================================
void networkMaintenanceTask(void* pvParameters) {
    (void)pvParameters;

    Serial.println("Network Maintenance Task running on Core 1");
    // Ensure the Task Watchdog monitors this thread so it catches any deadlocks
    esp_task_wdt_add(nullptr);

    for (;;) {
        esp_task_wdt_reset();

        const bool wifiConnected = maintainWifiConnection();

        if (wifiConnected) {
            checkNtpSync();

            // Akuisisi lokasi berjalan di sini, di luar task sensor, dan hanya
            // selama locationResolved false. refreshLocation() melayani cache
            // NVS seketika (<1 ms, tanpa pembatas) dan membatasi HANYA tahap
            // jaringannya ke LOCATION_RETRY_INTERVAL_MS (FW-003) dengan
            // HTTP_TIMEOUT_MS per upaya (FW-004, separuh timeout). Setelah
            // koordinat ada, flag tetap true sampai WiFi drop berikutnya
            // (clearLocationCoordinates + setLocationStatusWifiDisconnected).
            if (!locationResolved) {
                refreshLocation();
            }
        }

        vTaskDelay(pdMS_TO_TICKS(NETWORK_MAINTENANCE_INTERVAL_MS));
    }
}

