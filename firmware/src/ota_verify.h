// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef QUAKEALERT_OTA_VERIFY_H
#define QUAKEALERT_OTA_VERIFY_H

#include <stddef.h>
#include <stdint.h>

// Returns true if candidate semver (e.g. "7.1.0") is strictly newer than current ("7.0.0").
bool isNewerSemver(const char* candidate, const char* current);

// Returns true if url starts with allowedPrefix and contains no whitespace/control chars.
bool isAllowedOtaUrl(const char* url, const char* allowedPrefix);

// Returns true if hex is exactly 64 lowercase hexadecimal characters.
bool isValidSha256Hex(const char* hex);

// Formats canonical OTA signing string "ota|v1|<version>|<size>|<sha256>".
// Returns bytes written (excluding NUL), or 0 on invalid input or buffer overflow.
size_t formatOtaCanonical(const char* version,
                          uint32_t size,
                          const char* sha256Hex,
                          char* out,
                          size_t outSize);

// Constant-time comparison of two fixed-length hex strings.
bool constantTimeHexEqual(const char* a, const char* b, size_t len);

#endif  // QUAKEALERT_OTA_VERIFY_H
