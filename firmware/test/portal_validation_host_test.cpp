// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * Host unit tests for src/portal_validation.cpp (g++, no ESP32 needed).
 *
 * Ensures firmware /config accepts server-issued provisioning_secret strings
 * ("sec_" + 64 hex chars = 68 chars) as well as bare 64-char hex keys, while
 * rejecting malformed/weak keys and invalid station IDs.
 */

#include "../src/portal_validation.h"

#include <cstdio>

static int failures = 0;

static void expectBool(const char* name, bool got, bool want) {
    if (got != want) {
        std::printf("FAIL %s: got=%s want=%s\n", name,
                    got ? "true" : "false",
                    want ? "true" : "false");
        ++failures;
    }
}

static void testHmacKeyValidation() {
    // Exact format minted by server HandleProvision -> randomSecret():
    // "sec_" + 64 uppercase hex characters (68 chars total).
    expectBool("server sec_ + 64 upper hex",
               isValidHmacKey("sec_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"),
               true);
    expectBool("sec_ + 64 lower hex",
               isValidHmacKey("sec_0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
               true);
    expectBool("bare 64 hex",
               isValidHmacKey("0123456789ABCDEF0123456789abcdef0123456789ABCDEF0123456789abcdef"),
               true);

    // Rejections: null, empty, weak, wrong length, wrong prefix, non-hex.
    expectBool("nullptr", isValidHmacKey(nullptr), false);
    expectBool("empty", isValidHmacKey(""), false);
    expectBool("prefix only", isValidHmacKey("sec_"), false);
    expectBool("weak short", isValidHmacKey("weak-secret"), false);
    expectBool("sec_ + 63 hex (too short)",
               isValidHmacKey("sec_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDE"),
               false);
    expectBool("sec_ + 65 hex (too long)",
               isValidHmacKey("sec_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0"),
               false);
    expectBool("bare 63 hex",
               isValidHmacKey("0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDE"),
               false);
    expectBool("wrong prefix case SEC_",
               isValidHmacKey("SEC_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"),
               false);
    expectBool("wrong prefix tok_",
               isValidHmacKey("tok_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"),
               false);
    expectBool("sec_ + non-hex char G",
               isValidHmacKey("sec_0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEG"),
               false);
}

static void testStationIdValidation() {
    expectBool("valid NODE-7AA8B39A", isValidStationId("NODE-7AA8B39A"), true);
    expectBool("valid NODE-00000000", isValidStationId("NODE-00000000"), true);
    expectBool("lowercase rejected", isValidStationId("NODE-7aa8b39a"), false);
    expectBool("wrong prefix", isValidStationId("SEIS-7AA8B39A"), false);
    expectBool("too short", isValidStationId("NODE-7AA8B39"), false);
    expectBool("too long", isValidStationId("NODE-7AA8B39AA"), false);
    expectBool("nullptr", isValidStationId(nullptr), false);
}

int main() {
    testHmacKeyValidation();
    testStationIdValidation();

    if (failures != 0) {
        std::printf("\n%d pemeriksaan portal_validation GAGAL\n", failures);
        return 1;
    }
    std::printf("semua pemeriksaan portal_validation host lulus\n");
    return 0;
}
