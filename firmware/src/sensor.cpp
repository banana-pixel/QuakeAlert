// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Sensor & Detection Implementation
 */

#include "sensor.h"
#include "config.h"
#include "detector.h"
#include "state.h"
#include "utils.h"
#include "canonical.h"

#include <Wire.h>
#include <WiFi.h>
#include <esp_task_wdt.h>
#include <math.h>

static DetectorConfig makeDetectorConfig() {
    DetectorConfig cfg{};
    cfg.baselineAlpha = BASELINE_ALPHA;
    cfg.staAlpha = STA_ALPHA;
    cfg.ltaAlpha = LTA_ALPHA;
    cfg.minLtaClamp = MIN_LTA_CLAMP;
    cfg.triggerRatio = STA_LTA_TRIGGER_RATIO;
    cfg.detriggerRatio = STA_LTA_DETRIGGER_RATIO;
    cfg.minStaThresholdGal = MIN_STA_THRESHOLD_GAL;
    cfg.dataRatio = DATA_RATIO;
    cfg.confirmationDurationMs = CONFIRMATION_DURATION_MS;
    cfg.maxEventDurationMs = MAX_EVENT_DURATION_MS;
    cfg.cooldownPeriodMs = EVENT_COOLDOWN_PERIOD_MS;
    cfg.warmupTimeMs = LTA_WARMUP_TIME_MS;
    cfg.bandpassEnabled = BANDPASS_FILTER_ENABLED;
    return cfg;
}

static SeismicDetector detector(makeDetectorConfig());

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
    if (!xSemaphoreTake(i2cMutex, pdMS_TO_TICKS(2000))) {
        Serial.println("Failed to take mutex for MPU init");
        return;
    }

    Wire.begin(SDA_PIN, SCL_PIN);
    Wire.setClock(400000);
    Wire.setTimeOut(3000);

    Serial.println("Initializing MPU...");
    esp_task_wdt_reset();
    mpu.initialize();
    esp_task_wdt_reset();

    mpu.setClockSource(MPU6050_CLOCK_PLL_ZGYRO);
    mpu.setFullScaleGyroRange(MPU6050_GYRO_FS_500);
    mpu.setFullScaleAccelRange(MPU6050_ACCEL_FS_4);
    mpu.setDLPFMode(MPU6050_DLPF_BW_10);
    mpu.setRate(4);  // 1 kHz / (1 + 4) = 200 Hz -> 100 Hz DMP FIFO output

    pinMode(INTERRUPT_PIN, INPUT);
    esp_task_wdt_reset();
    devStatus = mpu.dmpInitialize();
    esp_task_wdt_reset();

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
        detector.init(millis());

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
    const uint32_t durMs = static_cast<uint32_t>(nowMs - eventStartTime);
    portENTER_CRITICAL(&reportMux);
    pendingPrelim.maxPga = peakPga;
    pendingPrelim.durationMs = durMs;
    pendingPrelim.duration = durMs / 1000.0f;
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

            detector.resetAfterSensorFault(millis());
            eventInProgress = false;
            potentialEvent = false;
            pga = 0.0f;
            prelimPending = false;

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

    const unsigned long nowMs = millis();
    const DetectorStepResult step = detector.step(aaReal.x, aaReal.y, aaReal.z, nowMs);
    if (step.warmupActive) {
        return;
    }

    if (step.potentialTriggered) {
        potentialEvent = true;
        Serial.printf(
            "[STA/LTA] Trigger! ratio=%.2f  STA=%.2f gal  LTA=%.2f gal\n",
            step.ratio,
            step.sta,
            step.lta
        );
    }

    if (step.potentialCancelled) {
        potentialEvent = false;
        Serial.printf("[STA/LTA] Trigger cancelled (transient). ratio=%.2f\n", step.ratio);
    }

    if (step.eventConfirmed) {
        eventInProgress = true;
        eventStartTime = step.confirmedOnsetMillis;
        pga = step.peakPga;
        Serial.println("[STA/LTA] Event confirmed - PGA tracking started.");

        inBootSeq++;
        currentObsSeq = composeObsSeq(bootCount, inBootSeq);

        prelimPending = true;
        prelimWindowEndMillis = nowMs + PRELIM_WINDOW_MS;

        portENTER_CRITICAL(&eventTriggerMux);
        eventTriggered = true;
        portEXIT_CRITICAL(&eventTriggerMux);
    }

    if (detector.isEventInProgress()) {
        pga = step.peakPga;
        if (prelimPending && static_cast<long>(nowMs - prelimWindowEndMillis) >= 0) {
            flushPendingPrelim(pga, nowMs);
        }
    }

    if (step.eventEnded) {
        if (step.eventTimedOut) {
            Serial.println("[STA/LTA] Event forced end (timeout)");
        }

        const unsigned long detriggerMs = nowMs;
        const float finalPga = step.peakPga;
        const uint32_t durMs = static_cast<uint32_t>(detriggerMs - eventStartTime);

        if (prelimPending) {
            flushPendingPrelim(finalPga, detriggerMs);
        }

        portENTER_CRITICAL(&reportMux);
        const bool sameObs = (pendingReport.obsSeq == currentObsSeq);
        pendingReport.maxPga = finalPga;
        pendingReport.durationMs = durMs;
        pendingReport.duration = durMs / 1000.0f;
        pendingReport.timestamp = detriggerMs;
        pendingReport.obsSeq = currentObsSeq;
        pendingReport.onsetMillis = eventStartTime;
        pendingReport.detriggerMillis = detriggerMs;
        pendingReport.ready = true;
        if (!sameObs || !pendingReport.processed) {
            pendingReport.publishAttempts = 0;
            pendingReport.lastAttemptMs = 0;
        }
        pendingReport.processed = false;
        portEXIT_CRITICAL(&reportMux);

        lastReportTime = detriggerMs;
        eventInProgress = false;
        potentialEvent = false;
        alertSent = false;
        pga = 0.0f;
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
    uint8_t consecutiveTimeouts = 0;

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
            consecutiveTimeouts = 0;
            processSensorData();
            updateSensorStatusLed();
        } else {
            esp_task_wdt_reset();
            consecutiveTimeouts++;
            if (DMPReady && consecutiveTimeouts >= MPU_INT_SILENCE_TIMEOUT_COUNT) {
                Serial.println("MPU6050 interrupt silence detected — marking DMPReady=false for recovery");
                DMPReady = false;
                consecutiveTimeouts = 0;
                detector.resetAfterSensorFault(millis());
                eventInProgress = false;
                potentialEvent = false;
                pga = 0.0f;
                prelimPending = false;
            }
            updateSensorStatusLed();
            if (!DMPReady && (millis() - lastReinitAttemptMs >= MPU_REINIT_INTERVAL_MS)) {
                lastReinitAttemptMs = millis();
                Serial.println("MPU6050 not ready — attempting recovery init...");
                initMPU();
            }
        }
    }
}