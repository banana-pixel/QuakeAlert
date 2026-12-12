// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef QUAKEALERT_OTA_H
#define QUAKEALERT_OTA_H

// Called from loop(): confirms a pending OTA image once Wi-Fi, MQTT, and MPU6050
// are healthy, or triggers rollback & reboot if OTA_VERIFY_TIMEOUT_MS expires.
void otaCheckRollbackHealth();

// Called from networkMaintenanceTask() when Wi-Fi is connected: checks
// OTA_MANIFEST_URL on demand (MQTT "ota" command) or every OTA_CHECK_INTERVAL_MS.
void otaMaintenanceTick();

#endif  // QUAKEALERT_OTA_H
