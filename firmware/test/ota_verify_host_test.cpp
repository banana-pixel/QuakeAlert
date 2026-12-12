// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "../src/ota_verify.h"

#include <cassert>
#include <cstdio>
#include <cstring>

int main() {
    // Semver comparisons
    assert(isNewerSemver("7.1.0", "7.0.0"));
    assert(isNewerSemver("7.0.1", "7.0.0"));
    assert(isNewerSemver("8.0.0", "7.9.9"));
    assert(!isNewerSemver("7.0.0", "7.0.0"));
    assert(!isNewerSemver("6.9.9", "7.0.0"));
    assert(!isNewerSemver("7.1", "7.0.0"));
    assert(!isNewerSemver("", "7.0.0"));

    // URL allowlist
    const char* prefix = "https://api.quakealert.web.id/firmware/";
    assert(isAllowedOtaUrl("https://api.quakealert.web.id/firmware/quakealert-7.1.0.bin", prefix));
    assert(!isAllowedOtaUrl("https://evil.example/firmware/a.bin", prefix));
    assert(!isAllowedOtaUrl("http://api.quakealert.web.id/firmware/a.bin", prefix));
    assert(!isAllowedOtaUrl(prefix, prefix));
    assert(!isAllowedOtaUrl("https://api.quakealert.web.id/firmware/a b.bin", prefix));

    // SHA-256 hex validation
    const char* goodSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    assert(isValidSha256Hex(goodSha));
    assert(!isValidSha256Hex("0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef"));
    assert(!isValidSha256Hex("short"));

    // Canonical string formatting
    char buf[160];
    const size_t n = formatOtaCanonical("7.1.0", 1014201, goodSha, buf, sizeof(buf));
    assert(n > 0);
    assert(strcmp(buf, "ota|v1|7.1.0|1014201|0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef") == 0);
    assert(formatOtaCanonical("7.1.0", 0, goodSha, buf, sizeof(buf)) == 0);
    assert(formatOtaCanonical("7.1.0", 1024, goodSha, buf, 16) == 0);

    // Constant-time hex equality
    assert(constantTimeHexEqual(goodSha, goodSha, 64));
    const char* otherSha = "1123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    assert(!constantTimeHexEqual(goodSha, otherSha, 64));

    std::printf("semua pemeriksaan ota_verify host lulus\n");
    return 0;
}
