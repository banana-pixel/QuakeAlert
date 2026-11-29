// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Sensor & Detection Implementation
 */

#include "sensor.h"
#include "config.h"
#include "state.h"
#include "utils.h"
#include "canonical.h"

#include <Wire.h>
#include <WiFi.h>
#include <esp_task_wdt.h>
#include <math.h>

static float baselineEMA = 0.0f;
static float sta = 0.0f;
static float lta = MIN_LTA_CLAMP;

// Ensure Arduino LED define exists in this translation unit too
#ifndef LED_BUILTIN
#define LED_BUILTIN LED_BUILTIN_PIN
#endif

void IRAM_ATTR DMPDataReady() {
    BaseType_t higherPriorityTaskWoken = pdFALSE;

    if (mpuInterruptSemaphore != nullptr) {
        xSemaphoreGiveFromISR(mpuInterruptSemaphore, &higherPriorityTaskWoken);
    }

    if (higherPriorityTaskWoken == pdTRUE) {
        portYIELD_FROM_ISR();
    }
}

// obs_seq event yang sedang berjalan. File-static: onset dan detrigger keduanya
// dieksekusi oleh SensorTask, jadi tidak ada pembaca lintas-task dan tidak ada
// yang perlu dilindungi mutex.
static int64_t currentObsSeq = 0;

// Jendela puncak PRELIM (D-039). prelimPending menandai bahwa event yang sudah
// terkonfirmasi belum menerbitkan PRELIM-nya; prelimWindowEndMillis adalah
// tenggat millis() saat jendela puncak PRELIM_WINDOW_MS (dihitung dari
// konfirmasi) tutup. Keduanya file-static dengan alasan yang sama seperti
// currentObsSeq: hanya SensorTask yang menyentuhnya.
static bool prelimPending = false;
static unsigned long prelimWindowEndMillis = 0UL;

bool initializeSensorInterrupts() {
    if (mpuInterruptSemaphore == nullptr) {
        return false;
    }

    xSemaphoreTake(mpuInterruptSemaphore, 0);
    attachInterrupt(digitalPinToInterrupt(INTERRUPT_PIN), DMPDataReady, RISING);
    return true;
}

void initMPU() {
    Wire.begin(SDA_PIN, SCL_PIN);
    Wire.setClock(400000);
    Wire.setTimeOut(3000);

    if (!xSemaphoreTake(i2cMutex, pdMS_TO_TICKS(2000))) {
        Serial.println("Failed to take mutex for MPU init");
        return;
    }

    Serial.println("Initializing MPU...");
    mpu.initialize();

    mpu.setClockSource(MPU6050_CLOCK_PLL_ZGYRO);
    mpu.setFullScaleGyroRange(MPU6050_GYRO_FS_500);
    mpu.setFullScaleAccelRange(MPU6050_ACCEL_FS_4);
    mpu.setDLPFMode(MPU6050_DLPF_BW_10);
    mpu.setRate(4);  // 1 kHz / (1 + 4) = 200 Hz -> 100 Hz DMP FIFO output

    pinMode(INTERRUPT_PIN, INPUT);
    devStatus = mpu.dmpInitialize();

    if (devStatus == 0) {
        // Keep FS_4 (8192 LSB/g): ElectronicCats MPU6050::PID() computes
        // gravity = 32768 >> FS, which overflows int16_t at FS_2 (32768) and
        // hangs CalibrateAccel forever. Keep SMPLRT_DIV=4 (200 Hz -> 100 Hz DMP)
        // so STA_ALPHA/LTA_ALPHA (tuned for 100 Hz) don't slow down 10x!
        mpu.setFullScaleAccelRange(MPU6050_ACCEL_FS_4);
        mpu.setDLPFMode(MPU6050_DLPF_BW_10);
        mpu.setRate(4);

        esp_task_wdt_reset();
        mpu.CalibrateAccel(15);
        esp_task_wdt_reset();
        mpu.CalibrateGyro(15);
        esp_task_wdt_reset();
        mpu.setDMPEnabled(true);
        mpu.resetFIFO();
        DMPReady = true;
        packetSize = mpu.dmpGetFIFOPacketSize();

        int16_t ax = 0, ay = 0, az = 0;
        mpu.getAcceleration(&ax, &ay, &az);
        const float raw1gGal = sqrtf(
            static_cast<float>(ax) * ax +
            static_cast<float>(ay) * ay +
            static_cast<float>(az) * az
        ) * DATA_RATIO;

        if (initializeSensorInterrupts()) {
            Serial.printf("MPU6050 Initialized & Configured (FS=%u, DLPF=%u, 1g=%.1f gal, ISR semaphore)\n",
                          mpu.getFullScaleAccelRange(),
                          mpu.getDLPFMode(),
                          raw1gGal);
        } else {
            Serial.printf("MPU6050 init warning: interrupt semaphore not ready (FS=%u, DLPF=%u, 1g=%.1f gal)\n",
                          mpu.getFullScaleAccelRange(),
                          mpu.getDLPFMode(),
                          raw1gGal);
        }
    } else {
        DMPReady = false;
        Serial.printf("MPU6050 init failed: %u\n", devStatus);
    }

    xSemaphoreGive(i2cMutex);
}

// flushPendingPrelim mengisi slot pendingPrelim dengan puncak PRELIM dan
// menandainya siap-publish (handleAlerts memungutnya lewat servePendingSlot).
// Dipanggil SEKALI per event: saat jendela PRELIM_WINDOW_MS tutup, atau lebih
// awal bila event ditutup sebelum jendela habis (agar kontrak dua-publikasi
// tetap terpenuhi). pga yang diberikan pemanggil sudah puncak-berjalan, jadi
// PRELIM membawa guncangan terkuat dalam jendela itu, bukan sampel onset.
// nowMs adalah millis() saat flush: dipakai untuk timestamp dan dur_ms berjalan.
static void flushPendingPrelim(float peakPga, unsigned long nowMs) {
    portENTER_CRITICAL(&reportMux);
    pendingPrelim.maxPga = peakPga;
    pendingPrelim.duration = (nowMs - eventStartTime) / 1000.0f;
    pendingPrelim.timestamp = nowMs;
    pendingPrelim.obsSeq = currentObsSeq;
    pendingPrelim.onsetMillis = eventStartTime;
    pendingPrelim.detriggerMillis = 0UL;
    pendingPrelim.publishAttempts = 0;
    pendingPrelim.lastAttemptMs = 0UL;
    pendingPrelim.ready = true;
    pendingPrelim.processed = false;
    portEXIT_CRITICAL(&reportMux);
    prelimPending = false;
}

void processSensorData() {
    if (!DMPReady) {
        return;
    }

    if (!xSemaphoreTake(i2cMutex, pdMS_TO_TICKS(100))) {
        return;
    }

    const uint8_t intStatus = mpu.getIntStatus();
    if (intStatus & 0x10) {
        Serial.println("MPU FIFO overflow, resetting...");
        mpu.resetFIFO();
        mpuErrorCounter = 0;
        mpuOverflowCount++;
        xSemaphoreGive(i2cMutex);
        return;
    }

    if (mpu.dmpGetCurrentFIFOPacket(FIFOBuffer) == 0) {
        mpuErrorCounter++;
        if (mpuErrorCounter > MPU_ERROR_THRESHOLD_NOTIF) {
            Serial.println("MPU read errors exceeded threshold. Resetting FIFO...");
            mpu.resetFIFO();
            
            // Critical fix: reset STA/LTA variables so mathematical algorithms don't glitch 
            sta = 0.0f;
            lta = MIN_LTA_CLAMP;
            baselineEMA = 0.0f;
            
            mpuErrorCounter = 0;
        }
        xSemaphoreGive(i2cMutex);
        return;
    }

    mpuErrorCounter = 0;
    mpu.dmpGetQuaternion(&q, FIFOBuffer);
    mpu.dmpGetGravity(&gravity, &q);
    mpu.dmpGetAccel(&aa, FIFOBuffer);
    mpu.dmpGetLinearAccel(&aaReal, &aa, &gravity);
    
    // EXTREMELY IMPORTANT: Release I2C mutex BEFORE doing all the heavy sqrtf and fabsf math below. 
    // This allows the bus and other threads to operate while this thread does 100+ operations.
    xSemaphoreGive(i2cMutex);

    // One-time startup verification of actual DMP FIFO packet rate (expected ~100 Hz).
    static bool rateReported = false;
    static uint16_t rateSampleCount = 0;
    static unsigned long rateWindowStartMs = 0UL;
    if (!rateReported) {
        if (rateSampleCount == 0) {
            rateWindowStartMs = millis();
        }
        rateSampleCount++;
        if (rateSampleCount >= 200) {
            const unsigned long dtMs = millis() - rateWindowStartMs;
            const float hz = (dtMs > 0) ? (199000.0f / static_cast<float>(dtMs)) : 0.0f;
            Serial.printf("MPU6050 DMP rate verified: %.1f Hz (200 packets in %lu ms)\n", hz, dtMs);
            rateReported = true;
        }
    }

    // --- 1. Vector Magnitude (direct multiply — avoids slow powf()) ---
    const float vectorMagnitude = sqrtf(
        (aaReal.x * aaReal.x) +
        (aaReal.y * aaReal.y) +
        (aaReal.z * aaReal.z)
    ) * DATA_RATIO;

    // --- 2. EMA Baseline (gravity + DC-offset removal) ---
    // BASELINE_ALPHA is intentionally very small (0.005) so this EMA tracks
    // only the slow-moving gravity component and long-term sensor drift,
    // NOT the rapid accelerations of a seismic event.
    baselineEMA = (BASELINE_ALPHA * vectorMagnitude) + ((1.0f - BASELINE_ALPHA) * baselineEMA);

    // correctedMagnitude is gravity-free; all downstream detection uses this.
    const float correctedMagnitude = fabsf(vectorMagnitude - baselineEMA);

    // --- 3. STA / LTA EMA filters ---
    // STA_ALPHA (1/50 ≈ 0.02):  ~0.5 s time-constant at 100 Hz.
    //   Increase to make the detector respond faster (but noisier).
    //   Decrease to smooth out transient spikes (but slower onset detection).
    //
    // LTA_ALPHA (1/2000 = 0.0005): ~20 s time-constant at 100 Hz.
    //   Increase to let the noise floor adapt faster after sensor re-siting.
    //   Decrease for a more stable, robust floor in a fixed installation.
    //
    // LTA is frozen while eventInProgress is true so that the earthquake
    // energy itself does not inflate the noise floor estimate, which would
    // prematurely lower the STA/LTA ratio and detrigger the event early.
    sta = (STA_ALPHA * correctedMagnitude) + ((1.0f - STA_ALPHA) * sta);
    if (!eventInProgress) {
        lta = (LTA_ALPHA * correctedMagnitude) + ((1.0f - LTA_ALPHA) * lta);
    }

    // Ignore all detection logic during the LTA warm-up period so the
    // noise floor has time to settle before any triggers are evaluated.
    if (millis() < LTA_WARMUP_TIME_MS) {
        return;
    }

    // Clamp LTA to a minimum to prevent divide-by-zero in near-silence.
    const float ltaClamped = max(lta, MIN_LTA_CLAMP);
    const float ratio = sta / ltaClamped;

    // --- 4. Cooldown gate (skip detection if we are between events) ---
    if (!eventInProgress && (millis() - lastReportTime < EVENT_COOLDOWN_PERIOD_MS)) {
        return;
    }

    // --- 5. Trigger: potential-event detection ---
    if (!eventInProgress && !potentialEvent) {
        if (ratio >= STA_LTA_TRIGGER_RATIO && sta >= MIN_STA_THRESHOLD_GAL) {
            potentialEvent = true;
            potentialEventTime = millis();
            Serial.printf(
                "[STA/LTA] Trigger! ratio=%.2f  STA=%.2f gal  LTA=%.2f gal\n",
                ratio,
                sta,
                ltaClamped
            );
        }
    }

    // --- 6. Confirmation: hold above threshold for CONFIRMATION_DURATION_MS ---
    if (potentialEvent && !eventInProgress) {
        const bool stillAbove =
            (ratio >= STA_LTA_TRIGGER_RATIO && sta >= MIN_STA_THRESHOLD_GAL);

        if (stillAbove) {
            if (millis() - potentialEventTime >= CONFIRMATION_DURATION_MS) {
                eventInProgress = true;
                eventStartTime = potentialEventTime;
                // PGA tracking uses correctedMagnitude (gal) — the real physical force,
                // not the dimensionless STA/LTA ratio, so MQTT reports are meaningful.
                pga = correctedMagnitude;
                Serial.println("[STA/LTA] Event confirmed - PGA tracking started.");

                // obs_seq ditetapkan SEKALI di sini, pada onset, lalu dipakai oleh
                // PRELIM maupun FINAL. Itulah yang membuat kedua publikasi menjadi
                // SATU node bagi konsensus server, bukan dua.
                inBootSeq++;
                currentObsSeq = composeObsSeq(bootCount, inBootSeq);

                // PRELIM (D-039): puncaknya ditelusuri selama PRELIM_WINDOW_MS
                // sejak konfirmasi, lalu diterbitkan SEKALI dengan puncak jendela
                // itu, bukan sampel sesaat pada onset (yang selalu lebih rendah
                // dari puncak sebenarnya). Isi pendingPrelim ditunda sampai jendela
                // tutup di blok event aktif di bawah; di sini jendela hanya
                // dipersenjatai. eventTriggered TETAP ditandai pada onset karena ia
                // hanya menggerakkan state tampilan/LED, bukan observasi PRELIM.
                prelimPending = true;
                prelimWindowEndMillis = millis() + PRELIM_WINDOW_MS;

                portENTER_CRITICAL(&eventTriggerMux);
                eventTriggered = true;
                portEXIT_CRITICAL(&eventTriggerMux);
            }
        } else {
            potentialEvent = false;
            Serial.printf("[STA/LTA] Trigger cancelled (transient). ratio=%.2f\n", ratio);
        }
    }

    // --- 7. Active event: PGA tracking & de-trigger ---
    if (eventInProgress) {
        // Track peak correctedMagnitude (gal) throughout the event.
        pga = max(pga, correctedMagnitude);

        // PRELIM (D-039): tutup jendela puncak pada konfirmasi + PRELIM_WINDOW_MS
        // dan terbitkan PRELIM dengan puncak sepanjang jendela itu. Selisih dicor
        // ke signed agar aman terhadap wrap millis() (~49 hari). pga di atas sudah
        // puncak-berjalan, jadi PRELIM membawa guncangan terkuat pada ~1 s pertama.
        if (prelimPending && (long)(millis() - prelimWindowEndMillis) >= 0) {
            flushPendingPrelim(pga, millis());
        }

        const bool timeOutReached = (millis() - eventStartTime > MAX_EVENT_DURATION_MS);
        const bool ratioDropped = (ratio < STA_LTA_DETRIGGER_RATIO);

        if (ratioDropped || timeOutReached) {
            if (timeOutReached) {
                Serial.println("[STA/LTA] Event forced end (timeout)");
            }

            const unsigned long detriggerMs = millis();

            // Event yang ditutup sebelum jendela PRELIM habis tetap WAJIB
            // menerbitkan PRELIM lebih dulu: kontrak dua-publikasi (obs_seq sama)
            // tidak boleh menyusut jadi satu. Puncaknya adalah pga sampai detik ini.
            if (prelimPending) {
                flushPendingPrelim(pga, detriggerMs);
            }

            portENTER_CRITICAL(&reportMux);
            // Jangan timpa laporan yang masih menunggu publish ulang: ganti
            // isinya saja (PGA/durasi event terbaru), retry counter tetap jalan.
            pendingReport.maxPga = pga;
            pendingReport.duration = (detriggerMs - eventStartTime) / 1000.0f;
            pendingReport.timestamp = detriggerMs;
            pendingReport.obsSeq = currentObsSeq;
            pendingReport.onsetMillis = eventStartTime;
            pendingReport.detriggerMillis = detriggerMs;
            pendingReport.ready = true;
            if (!pendingReport.processed) {
                pendingReport.publishAttempts = 0;
                pendingReport.lastAttemptMs = 0;
            }
            pendingReport.processed = false;
            portEXIT_CRITICAL(&reportMux);

            lastReportTime = millis();
            eventInProgress = false;
            potentialEvent = false;
            alertSent = false;
            pga = 0.0f;
        }
    }
}

void updateSensorStatusLed() {
    if (!DMPReady || mpuErrorCounter > 5) {
        if (millis() - lastBlinkTime > 150) {
            lastBlinkTime = millis();
            ledState = !ledState;
            digitalWrite(LED_BUILTIN, ledState);
        }
    } else if (eventInProgress) {
        if (millis() - lastBlinkTime > 250) {
            lastBlinkTime = millis();
            ledState = !ledState;
            digitalWrite(LED_BUILTIN, ledState);
        }
    } else {
        digitalWrite(LED_BUILTIN, (WiFi.status() == WL_CONNECTED) ? LOW : HIGH);
    }
}

void sensorTask(void* pvParameters) {
    (void)pvParameters;

    Serial.println("Sensor Task running on Core 0");
    esp_task_wdt_add(nullptr);
    unsigned long lastReinitAttemptMs = 0UL;

    for (;;) {
        if (mpuInterruptSemaphore == nullptr) {
            esp_task_wdt_reset();
            vTaskDelay(pdMS_TO_TICKS(100));
            continue;
        }

        // FW-001: tunggu berbatas agar jika MPU gagal init / interrupt berhenti,
        // task tetap memberi makan WDT dan mencoba pemulihan berkala alih-alih
        // reboot-loop tiap 30 detik yang menggerus NVS flash.
        if (xSemaphoreTake(mpuInterruptSemaphore, pdMS_TO_TICKS(1000)) == pdTRUE) {
            esp_task_wdt_reset();
            processSensorData();
            updateSensorStatusLed();
        } else {
            esp_task_wdt_reset();
            updateSensorStatusLed();
            if (!DMPReady && (millis() - lastReinitAttemptMs >= MPU_REINIT_INTERVAL_MS)) {
                lastReinitAttemptMs = millis();
                Serial.println("MPU6050 not ready — attempting recovery init...");
                initMPU();
            }
        }
    }
}