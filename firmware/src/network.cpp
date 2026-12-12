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
 *   - Koordinat node dikelola oleh server saat registrasi/provisioning
 *     dari aplikasi; firmware tidak lagi melakukan auto-geolocation.
 */

#include "network.h"
#include "config.h"
#include "state.h"
#include "utils.h"
#include "mqtt.h"
#include "ota.h"
#include "portal_validation.h"

#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <ArduinoJson.h>
#include <esp_task_wdt.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include "secrets.h"

// ============================================================
// Internal helpers (anonymous namespace — translation-unit scope)
// ============================================================
namespace {

// Validasi station_id dan hmac_key (FW-005 + prefix sec_) hidup di
// portal_validation.cpp agar dapat diuji langsung lewat host test g++.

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
#ifdef SECRET_SOFTAP_PASS
    const char* softApPass = SECRET_SOFTAP_PASS;
    const bool usingCustomSoftApPass = true;
#else
    const char* softApPass = SOFTAP_DEFAULT_PASS;
    const bool usingCustomSoftApPass = false;
#endif
    const size_t softApPassLen = strlen(softApPass);
    if (softApPassLen < SOFTAP_MIN_PASS_LEN || softApPassLen > SOFTAP_MAX_PASS_LEN) {
        Serial.println("WARNING: SoftAP passphrase length invalid (must be 8..63); falling back to default");
        softApPass = SOFTAP_DEFAULT_PASS;
    }
    if (!WiFi.softAP(SOFTAP_SSID, softApPass)) {
        Serial.println("ERROR: Failed to start WPA2 SoftAP");
    } else if (usingCustomSoftApPass) {
        Serial.println("SoftAP 'QuakeSetup' started (WPA2, custom SECRET_SOFTAP_PASS)");
    } else {
        Serial.println("SoftAP 'QuakeSetup' started (WPA2, public default passphrase)");
    }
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
                    esp_task_wdt_reset();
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
                    const bool requestedTls = doc["mqtt_tls"] | true;
#ifndef ALLOW_INSECURE_MQTT_TLS
                    if (!requestedTls) {
                        Serial.println("WARNING: mqtt_use_tls=false ditolak pada build produksi.");
                    } else {
                        p.putBool(NVS_KEY_MQTT_TLS, true);
                    }
#else
                    p.putBool(NVS_KEY_MQTT_TLS, requestedTls);
#endif
                }
                if (doc["mqtt_user"].is<const char*>()) {
                    const char* mUser = doc["mqtt_user"] | "";
                    const size_t uLen = strlen(mUser);
                    if (uLen > 0 && uLen < MQTT_USER_BUFFER_SIZE) {
                        p.putString(NVS_KEY_MQTT_USER, mUser);
                    }
                }
                if (doc["mqtt_pass"].is<const char*>()) {
                    const char* mPass = doc["mqtt_pass"] | "";
                    const size_t pLen = strlen(mPass);
                    if (pLen > 0 && pLen < MQTT_PASS_BUFFER_SIZE) {
                        p.putString(NVS_KEY_MQTT_PASS, mPass);
                    }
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
                    if (!duplicate && currentSSID != SOFTAP_SSID) {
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
        setLokasiAlat("Community Node");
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
    return false;
}

// ============================================================
// checkNtpSync
// ============================================================
void checkNtpSync() {
    if (WiFi.status() != WL_CONNECTED) {
        if (getEpochMillis() <= 0) {
            setNtpSyncStatus(false);
        }
        return;
    }

    const unsigned long now = millis();
    const int64_t beforeEpoch = getEpochMillis();
    const unsigned long beforeMillis = millis();

    if (isNtpSynced && (now - lastNtpSync <= NTP_SYNC_INTERVAL_MS)) {
        return;
    }

    if (lastNtpAttempt != 0 && (now - lastNtpAttempt < NTP_RETRY_INTERVAL_MS)) {
        return;
    }

    lastNtpAttempt = now;
    Serial.println("Performing NTP Sync...");

    configTime(gmtOffset_sec, daylightOffset_sec, ntpServer, "pool.ntp.org", "time.google.com");

    struct tm timeinfo;
    if (getLocalTime(&timeinfo, 2000)) {
        setNtpSyncStatus(true);
        lastNtpSync = now;
        if (beforeEpoch > 0) {
            const int64_t afterEpoch = getEpochMillis();
            const int64_t expected = beforeEpoch + static_cast<int64_t>(millis() - beforeMillis);
            setClockOffsetMs(afterEpoch - expected);
        }
        Serial.println("NTP Synced Successfully");
    } else {
        if (getEpochMillis() <= 0) {
            setNtpSyncStatus(false);
        }
        Serial.println("NTP Sync Failed - Retrying later");
    }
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
            otaMaintenanceTick();
        }

        vTaskDelay(pdMS_TO_TICKS(NETWORK_MAINTENANCE_INTERVAL_MS));
    }
}

