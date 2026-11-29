// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Pure C++ validation helpers for SoftAP /config payloads.
 *
 * Kept free of Arduino/ESP32 headers so host unit tests (g++) compile and
 * verify the exact same rules that run on the device.
 */

#ifndef PORTAL_VALIDATION_H
#define PORTAL_VALIDATION_H

// Expected length of the 32-byte hex HMAC digest/secret body.
#define PORTAL_HMAC_HEX_LEN 64

// Prefix prepended to provisioning_secret by server HandleProvision ("sec_").
#define PORTAL_HMAC_PREFIX "sec_"
#define PORTAL_HMAC_PREFIX_LEN 4

// Returns true when id matches the server contract ^NODE-[0-9A-F]{8}$.
bool isValidStationId(const char* id);

// Returns true when key is either the server-issued "sec_" + 64 hex chars
// (68 chars total) or a bare 64-char hex key.
bool isValidHmacKey(const char* key);

#endif  // PORTAL_VALIDATION_H
