// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "ota_verify.h"

#include <stdio.h>
#include <string.h>

namespace {

bool parseSemver(const char* s, int& major, int& minor, int& patch) {
    if (s == nullptr || s[0] == '\0') {
        return false;
    }
    int vals[3] = {0, 0, 0};
    int idx = 0;
    const char* p = s;
    while (*p != '\0') {
        if (idx >= 3) {
            return false;
        }
        if (*p < '0' || *p > '9') {
            return false;
        }
        int v = 0;
        while (*p >= '0' && *p <= '9') {
            v = v * 10 + (*p - '0');
            if (v > 999999) {
                return false;
            }
            p++;
        }
        vals[idx++] = v;
        if (*p == '.') {
            p++;
            if (*p == '\0') {
                return false;
            }
        } else if (*p != '\0') {
            return false;
        }
    }
    if (idx != 3) {
        return false;
    }
    major = vals[0];
    minor = vals[1];
    patch = vals[2];
    return true;
}

}  // namespace

bool isNewerSemver(const char* candidate, const char* current) {
    int cMaj = 0, cMin = 0, cPat = 0;
    int curMaj = 0, curMin = 0, curPat = 0;
    if (!parseSemver(candidate, cMaj, cMin, cPat) ||
        !parseSemver(current, curMaj, curMin, curPat)) {
        return false;
    }
    if (cMaj != curMaj) return cMaj > curMaj;
    if (cMin != curMin) return cMin > curMin;
    return cPat > curPat;
}

bool isAllowedOtaUrl(const char* url, const char* allowedPrefix) {
    if (url == nullptr || allowedPrefix == nullptr) {
        return false;
    }
    const size_t prefixLen = strlen(allowedPrefix);
    const size_t urlLen = strlen(url);
    if (prefixLen == 0 || urlLen <= prefixLen) {
        return false;
    }
    if (strncmp(url, allowedPrefix, prefixLen) != 0) {
        return false;
    }
    for (size_t i = 0; i < urlLen; ++i) {
        const unsigned char c = static_cast<unsigned char>(url[i]);
        if (c <= 0x20 || c >= 0x7f) {
            return false;
        }
    }
    return true;
}

bool isValidSha256Hex(const char* hex) {
    if (hex == nullptr || strlen(hex) != 64) {
        return false;
    }
    for (size_t i = 0; i < 64; ++i) {
        const char c = hex[i];
        const bool isDigit = (c >= '0' && c <= '9');
        const bool isLowerHex = (c >= 'a' && c <= 'f');
        if (!isDigit && !isLowerHex) {
            return false;
        }
    }
    return true;
}

size_t formatOtaCanonical(const char* version,
                          uint32_t size,
                          const char* sha256Hex,
                          char* out,
                          size_t outSize) {
    if (version == nullptr || version[0] == '\0' || !isValidSha256Hex(sha256Hex) ||
        out == nullptr || outSize == 0 || size == 0) {
        return 0;
    }
    const int n = snprintf(out, outSize, "ota|v1|%s|%lu|%s",
                           version, static_cast<unsigned long>(size), sha256Hex);
    if (n <= 0 || static_cast<size_t>(n) >= outSize) {
        out[0] = '\0';
        return 0;
    }
    return static_cast<size_t>(n);
}

bool constantTimeHexEqual(const char* a, const char* b, size_t len) {
    if (a == nullptr || b == nullptr) {
        return false;
    }
    volatile unsigned char diff = 0;
    for (size_t i = 0; i < len; ++i) {
        diff |= static_cast<unsigned char>(a[i]) ^ static_cast<unsigned char>(b[i]);
    }
    return diff == 0;
}
