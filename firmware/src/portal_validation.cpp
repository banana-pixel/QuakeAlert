// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "portal_validation.h"

#include <stddef.h>
#include <string.h>

namespace {
bool isHexChar(char c) {
    return (c >= '0' && c <= '9') ||
           (c >= 'a' && c <= 'f') ||
           (c >= 'A' && c <= 'F');
}

bool isUpperHexChar(char c) {
    return (c >= '0' && c <= '9') ||
           (c >= 'A' && c <= 'F');
}
}  // namespace

bool isValidStationId(const char* id) {
    if (id == nullptr || strlen(id) != 13) return false;
    if (strncmp(id, "NODE-", 5) != 0) return false;
    for (size_t i = 5; i < 13; ++i) {
        if (!isUpperHexChar(id[i])) return false;
    }
    return true;
}

bool isValidHmacKey(const char* key) {
    if (key == nullptr) return false;
    const size_t len = strlen(key);
    size_t hexStart = 0;
    if (len == PORTAL_HMAC_PREFIX_LEN + PORTAL_HMAC_HEX_LEN) {
        if (strncmp(key, PORTAL_HMAC_PREFIX, PORTAL_HMAC_PREFIX_LEN) != 0) {
            return false;
        }
        hexStart = PORTAL_HMAC_PREFIX_LEN;
    } else if (len != PORTAL_HMAC_HEX_LEN) {
        return false;
    }

    for (size_t i = 0; i < PORTAL_HMAC_HEX_LEN; ++i) {
        if (!isHexChar(key[hexStart + i])) return false;
    }
    return true;
}
