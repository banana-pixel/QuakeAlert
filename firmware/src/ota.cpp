// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "ota.h"

#include "config.h"
#include "mqtt.h"
#include "mqtt_tls.h"
#include "ota_pubkey.h"
#include "ota_verify.h"
#include "state.h"

#include <Arduino.h>
#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <Update.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <esp_ota_ops.h>
#include <esp_task_wdt.h>
#include <mbedtls/base64.h>
#include <mbedtls/pk.h>
#include <mbedtls/sha256.h>
#include <string.h>

namespace {

unsigned long lastOtaCheckMs = 0;
bool otaConfirmedThisBoot = false;

bool verifyManifestSignature(const char* canonical,
                             size_t canonicalLen,
                             const char* sigBase64) {
    if (canonical == nullptr || canonicalLen == 0 ||
        sigBase64 == nullptr || sigBase64[0] == '\0') {
        return false;
    }

    uint8_t sigDer[128];
    size_t sigLen = 0;
    if (mbedtls_base64_decode(sigDer, sizeof(sigDer), &sigLen,
                              reinterpret_cast<const unsigned char*>(sigBase64),
                              strlen(sigBase64)) != 0) {
        Serial.println("OTA: base64 signature decode failed");
        return false;
    }

    uint8_t hash[32];
    mbedtls_sha256_context shaCtx;
    mbedtls_sha256_init(&shaCtx);
    mbedtls_sha256_starts_ret(&shaCtx, 0);
    mbedtls_sha256_update_ret(&shaCtx,
                              reinterpret_cast<const unsigned char*>(canonical),
                              canonicalLen);
    mbedtls_sha256_finish_ret(&shaCtx, hash);
    mbedtls_sha256_free(&shaCtx);

    mbedtls_pk_context pk;
    mbedtls_pk_init(&pk);
    const int parseRc = mbedtls_pk_parse_public_key(
        &pk,
        reinterpret_cast<const unsigned char*>(OTA_PUBLIC_KEY_PEM),
        strlen(OTA_PUBLIC_KEY_PEM) + 1);
    if (parseRc != 0) {
        mbedtls_pk_free(&pk);
        Serial.printf("OTA: pubkey parse failed (%d)\n", parseRc);
        return false;
    }

    const int verifyRc = mbedtls_pk_verify(&pk, MBEDTLS_MD_SHA256,
                                           hash, sizeof(hash),
                                           sigDer, sigLen);
    mbedtls_pk_free(&pk);
    if (verifyRc != 0) {
        Serial.printf("OTA: ECDSA signature verification FAILED (%d)\n", verifyRc);
        return false;
    }
    return true;
}

void performSignedOtaUpdate() {
    if (!mqttTlsClockReady()) {
        Serial.println("OTA: skipped (NTP clock not ready for TLS)");
        return;
    }
    if (eventInProgress || potentialEvent || pendingPrelim.ready || pendingReport.ready) {
        Serial.println("OTA: deferred (seismic event active)");
        return;
    }

    WiFiClientSecure tlsClient;
    applyPinnedOtaTlsCa(tlsClient);
    tlsClient.setTimeout(OTA_HTTP_TIMEOUT_MS / 1000);

    HTTPClient http;
    http.setTimeout(OTA_HTTP_TIMEOUT_MS);
    http.setFollowRedirects(HTTPC_DISABLE_FOLLOW_REDIRECTS);
    if (!http.begin(tlsClient, OTA_MANIFEST_URL)) {
        Serial.println("OTA: HTTPClient begin manifest failed");
        return;
    }

    const int code = http.GET();
    if (code != HTTP_CODE_OK) {
        Serial.printf("OTA: manifest HTTP %d\n", code);
        http.end();
        return;
    }

    String manifestBody = http.getString();
    http.end();

    DynamicJsonDocument doc(1024);
    DeserializationError jsonErr = deserializeJson(doc, manifestBody);
    if (jsonErr) {
        Serial.printf("OTA: manifest JSON parse failed: %s\n", jsonErr.c_str());
        return;
    }

    const char* version = doc["version"] | "";
    const char* url = doc["url"] | "";
    const uint32_t size = doc["size"] | 0U;
    const char* sha256Hex = doc["sha256"] | "";
    const char* sigB64 = doc["signature"] | "";

    if (!isNewerSemver(version, FIRMWARE_VERSION)) {
        Serial.printf("OTA: up to date (current=%s, manifest=%s)\n", FIRMWARE_VERSION, version);
        return;
    }
    if (!isAllowedOtaUrl(url, OTA_ALLOWED_URL_PREFIX)) {
        Serial.println("OTA: rejected disallowed URL");
        publishOtaStatus("ota_rejected", "invalid_url");
        return;
    }
    if (size == 0 || size > OTA_MAX_IMAGE_SIZE) {
        Serial.printf("OTA: rejected size %lu\n", static_cast<unsigned long>(size));
        publishOtaStatus("ota_rejected", "invalid_size");
        return;
    }
    if (!isValidSha256Hex(sha256Hex)) {
        Serial.println("OTA: rejected invalid sha256");
        publishOtaStatus("ota_rejected", "invalid_sha256");
        return;
    }

    char canonical[160];
    const size_t canonicalLen = formatOtaCanonical(version, size, sha256Hex, canonical, sizeof(canonical));
    if (canonicalLen == 0 || !verifyManifestSignature(canonical, canonicalLen, sigB64)) {
        publishOtaStatus("ota_rejected", "bad_signature");
        return;
    }

    Serial.printf("OTA: verified manifest %s (%lu bytes), downloading...\n",
                  version, static_cast<unsigned long>(size));
    publishOtaStatus("ota_downloading", version);

    HTTPClient binHttp;
    binHttp.setTimeout(OTA_HTTP_TIMEOUT_MS);
    binHttp.setFollowRedirects(HTTPC_DISABLE_FOLLOW_REDIRECTS);
    if (!binHttp.begin(tlsClient, url)) {
        Serial.println("OTA: HTTPClient begin binary failed");
        return;
    }

    const int binCode = binHttp.GET();
    if (binCode != HTTP_CODE_OK) {
        Serial.printf("OTA: binary HTTP %d\n", binCode);
        binHttp.end();
        publishOtaStatus("ota_failed", "http_error");
        return;
    }

    const int contentLen = binHttp.getSize();
    if (contentLen > 0 && static_cast<uint32_t>(contentLen) != size) {
        Serial.printf("OTA: content-length mismatch (%d != %lu)\n",
                      contentLen, static_cast<unsigned long>(size));
        binHttp.end();
        publishOtaStatus("ota_failed", "size_mismatch");
        return;
    }

    if (!Update.begin(size, U_FLASH)) {
        Serial.printf("OTA: Update.begin failed (%u)\n", Update.getError());
        binHttp.end();
        publishOtaStatus("ota_failed", "flash_begin_failed");
        return;
    }

    WiFiClient* stream = binHttp.getStreamPtr();
    mbedtls_sha256_context shaCtx;
    mbedtls_sha256_init(&shaCtx);
    mbedtls_sha256_starts_ret(&shaCtx, 0);

    uint8_t buf[2048];
    uint32_t writtenTotal = 0;
    unsigned long lastDataMs = millis();

    while (writtenTotal < size) {
        esp_task_wdt_reset();
        const size_t avail = stream->available();
        if (avail == 0) {
            if (!binHttp.connected() || millis() - lastDataMs > OTA_HTTP_TIMEOUT_MS) {
                break;
            }
            delay(10);
            continue;
        }
        lastDataMs = millis();
        const uint32_t remaining = size - writtenTotal;
        const size_t toRead = (avail < sizeof(buf))
            ? ((avail < remaining) ? avail : remaining)
            : ((sizeof(buf) < remaining) ? sizeof(buf) : remaining);

        const int n = stream->readBytes(buf, toRead);
        if (n <= 0) {
            break;
        }
        mbedtls_sha256_update_ret(&shaCtx, buf, static_cast<size_t>(n));
        if (Update.write(buf, static_cast<size_t>(n)) != static_cast<size_t>(n)) {
            Serial.printf("OTA: Update.write failed (%u)\n", Update.getError());
            mbedtls_sha256_free(&shaCtx);
            Update.abort();
            binHttp.end();
            publishOtaStatus("ota_failed", "flash_write_failed");
            return;
        }
        writtenTotal += static_cast<uint32_t>(n);
    }

    binHttp.end();

    uint8_t digest[32];
    mbedtls_sha256_finish_ret(&shaCtx, digest);
    mbedtls_sha256_free(&shaCtx);

    if (writtenTotal != size) {
        Serial.printf("OTA: truncated download (%lu/%lu)\n",
                      static_cast<unsigned long>(writtenTotal),
                      static_cast<unsigned long>(size));
        Update.abort();
        publishOtaStatus("ota_failed", "truncated");
        return;
    }

    char actualSha[65];
    for (int i = 0; i < 32; ++i) {
        snprintf(actualSha + (i * 2), 3, "%02x", digest[i]);
    }
    actualSha[64] = '\0';

    if (!constantTimeHexEqual(actualSha, sha256Hex, 64)) {
        Serial.println("OTA: SHA-256 mismatch after download, aborting");
        Update.abort();
        publishOtaStatus("ota_failed", "sha256_mismatch");
        return;
    }

    if (!Update.end(true)) {
        Serial.printf("OTA: Update.end failed (%u)\n", Update.getError());
        publishOtaStatus("ota_failed", "flash_end_failed");
        return;
    }

    Serial.printf("OTA: applied %s, rebooting...\n", version);
    publishOtaStatus("ota_rebooting", version);
    delay(300);
    ESP.restart();
}

}  // namespace

extern "C" bool verifyRollbackLater() {
    // Defer OTA confirmation to otaCheckRollbackHealth() after Wi-Fi, MQTT,
    // and MPU6050 DMP are verified healthy instead of letting initArduino()
    // confirm the image before setup() runs.
    return true;
}

void otaCheckRollbackHealth() {
    if (otaConfirmedThisBoot) {
        return;
    }
    const esp_partition_t* running = esp_ota_get_running_partition();
    esp_ota_img_states_t otaState = ESP_OTA_IMG_UNDEFINED;
    if (running == nullptr || esp_ota_get_state_partition(running, &otaState) != ESP_OK ||
        otaState != ESP_OTA_IMG_PENDING_VERIFY) {
        otaConfirmedThisBoot = true;
        return;
    }

    if (WiFi.status() == WL_CONNECTED && mqttClient.connected() && DMPReady) {
        if (esp_ota_mark_app_valid_cancel_rollback() == ESP_OK) {
            otaConfirmedThisBoot = true;
            Serial.println("OTA: new firmware healthy, rollback cancelled");
            publishOtaStatus("ota_confirmed", FIRMWARE_VERSION);
        }
        return;
    }

    if (millis() >= OTA_VERIFY_TIMEOUT_MS) {
        Serial.println("OTA: health check timeout, rolling back to previous firmware!");
        esp_ota_mark_app_invalid_rollback_and_reboot();
    }
}

void otaMaintenanceTick() {
    const unsigned long now = millis();
    const bool periodicDue = (now - lastOtaCheckMs >= OTA_CHECK_INTERVAL_MS);
    if (!otaCheckRequested && !periodicDue) {
        return;
    }
    otaCheckRequested = false;
    lastOtaCheckMs = now;
    performSignedOtaUpdate();
}
