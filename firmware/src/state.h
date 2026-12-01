// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Shared State
 * Global variables and structures used across modules.
 */

#ifndef STATE_H
#define STATE_H

#include <Arduino.h>
#include <Preferences.h>
#include <PubSubClient.h>
#include <WiFiClientSecure.h>
#include "config.h"
#include "I2Cdev.h"
#include "MPU6050_6Axis_MotionApps20.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

// ========================================
// CREDENTIALS (secrets.h fallback, dioverride NVS via loadBrokerConfig)
// ========================================
extern char mqtt_server[MQTT_BROKER_BUFFER_SIZE];
extern int  mqtt_port;
extern bool mqtt_use_tls;   // false = plaintext dev (tcp://), true = WiFiClientSecure
extern const char* mqtt_user;
extern const char* mqtt_password;

// ========================================
// NTP
// ========================================
extern const char* ntpServer;
extern const long gmtOffset_sec;
extern const int daylightOffset_sec;

// ========================================
// GLOBAL OBJECTS
// ========================================
extern MPU6050 mpu;
extern TaskHandle_t SensorTask;
extern TaskHandle_t NetworkMaintenanceTask;
extern WiFiClientSecure espClient;
extern PubSubClient mqttClient;
extern SemaphoreHandle_t i2cMutex;
extern SemaphoreHandle_t mpuInterruptSemaphore;

// ========================================
// STRUCTURES
// ========================================
// EventReport adalah satu observasi yang menunggu publish. Ada DUA slot
// (pendingPrelim, pendingReport) dan bukan satu, karena protokol v2 memublikasikan
// tepat dua kali per event (PRELIM setelah jendela puncak singkat sejak konfirmasi
// per D-039, FINAL saat event ditutup) dan keduanya dapat sedang di-retry secara
// bersamaan: satu slot berarti FINAL akan menimpa PRELIM yang belum terkirim,
// sehingga observasi paling dini, satu-satunya yang punya nilai peringatan, justru
// yang hilang.
//
// onsetMillis/detriggerMillis disimpan sebagai millis(), BUKAN epoch. Seluruh
// pewaktuan di sensor.cpp adalah millis(), dan konversi ke epoch dilakukan saat
// publish (epochAtMillis): sebuah node yang NTP-nya baru sinkron SETELAH onset
// tetap dapat melaporkan onset yang benar, sedangkan epoch yang dibekukan pada
// saat onset akan selamanya 0.
struct EventReport {
    bool ready;
    float maxPga;
    float duration;
    uint32_t durationMs;
    unsigned long timestamp;
    bool processed;
    uint8_t publishAttempts;   // jumlah percobaan publish trigger yang sudah dilakukan
    unsigned long lastAttemptMs; // millis() percobaan publish terakhir (untuk backoff)
    int64_t obsSeq;              // (boot_count << 16) | in_boot_seq — sama utk PRELIM & FINAL
    unsigned long onsetMillis;   // millis() onset terkonfirmasi
    unsigned long detriggerMillis; // millis() event ditutup; hanya bermakna pada FINAL
};

// ========================================
// MUTEXES / CRITICAL SECTIONS
// ========================================
extern portMUX_TYPE reportMux;
extern portMUX_TYPE eventTriggerMux;
extern SemaphoreHandle_t stateMutex;

// ========================================
// VOLATILE / SYNC STATE
// ========================================
extern volatile EventReport pendingPrelim;
extern volatile EventReport pendingReport;
extern volatile bool eventTriggered;
extern volatile bool rebootRequestReceived;

// ========================================
// SENSOR STATE
// ========================================
extern volatile bool DMPReady;
extern uint8_t devStatus;
extern uint16_t packetSize;
extern uint8_t FIFOBuffer[64];
extern Quaternion q;
extern VectorInt16 aa;
extern VectorInt16 aaReal;
extern VectorFloat gravity;

// ========================================
// APP STATE
// ========================================
extern char StationID[STATION_ID_BUFFER_SIZE];
extern char lokasiAlat[LOCATION_TEXT_BUFFER_SIZE];
extern bool potentialEvent;
extern bool eventInProgress;
extern bool alertSent;
extern float pga;
extern bool ledState;
extern bool isNtpSynced;
extern bool startupMessageSent;
extern bool locationResolved;

// ========================================
// TIMERS
// ========================================
extern unsigned long potentialEventTime;
extern unsigned long eventStartTime;
extern unsigned long lastReportTime;
extern unsigned long lastBlinkTime;
extern unsigned long lastNtpSync;
extern unsigned long lastNtpAttempt;
extern unsigned long lastWifiCheck;
extern unsigned long lastMqttAttempt;
extern unsigned long lastHeartbeat;

// ========================================
// COUNTERS & METRICS
// ========================================
extern uint32_t mpuOverflowCount;
extern uint32_t totalEventsDetected;
extern int mpuErrorCounter;
extern uint32_t minHeapSeen;
extern float maxHeapFragmentationSeen;
extern unsigned long lastHeapCheck;
extern int bootCount;
// Penghitung observasi dalam boot ini (RAM, tidak persist). Bit rendah obs_seq;
// bit tingginya bootCount, sehingga tidak ada penulisan NVS per event.
extern uint16_t inBootSeq;
extern Preferences preferences;

// ========================================
// LAST EVENT INFO
// ========================================
extern char lastPgaStr[16];
extern char lastEventTime[TIME_TEXT_BUFFER_SIZE];

// ========================================
// GEO
// ========================================
extern float stationLat;
extern float stationLon;

// ========================================
// NETWORK MAINTENANCE STATE
// ========================================
extern uint32_t wifiFailCount;
extern unsigned long lastLocRetry;

#endif  // STATE_H