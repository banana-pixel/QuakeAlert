// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

/**
 * QuakeAlert ESP32 - Embedded ECDSA P-256 public key for signed OTA manifests.
 *
 * Only the public key lives in the repository; the matching private key is
 * kept offline by the operator and used by firmware/scripts/sign-ota.sh.
 */

#ifndef QUAKEALERT_OTA_PUBKEY_H
#define QUAKEALERT_OTA_PUBKEY_H

static const char OTA_PUBLIC_KEY_PEM[] =
    "-----BEGIN PUBLIC KEY-----\n"
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAELnUIt5mozU/ZPYktLf9M4w25LHQ0\n"
    "erV0Bueerlu6YHeuzgYtsyUQCZx+3vM4MPYV55Gen0ZhU8QfRlBI/P0giA==\n"
    "-----END PUBLIC KEY-----\n";

#endif  // QUAKEALERT_OTA_PUBKEY_H
