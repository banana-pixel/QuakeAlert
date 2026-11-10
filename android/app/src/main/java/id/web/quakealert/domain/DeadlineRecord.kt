// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

const val TERMINAL_HORIZON_MS: Long = 960_000L
const val MAX_REAL_TOMBSTONES: Int = 2_048
const val MAX_TEST_TOMBSTONES: Int = 256

/**
 * Indivisible deadline record (CKPT-T04-058 D2/D3).
 * Comparisons and merges use normalized elapsedRealtime.
 */
data class DeadlineRecord(
    val bootCount: Int,
    val elapsedAtWriteMs: Long,
    val elapsedDeadlineMs: Long,
    val carryUsed: Boolean,
) {
    init {
        require(bootCount >= -1) { "bootCount must be >= -1: $bootCount" }
        require(elapsedAtWriteMs >= 0L) { "elapsedAtWriteMs must be >= 0: $elapsedAtWriteMs" }
        require(elapsedDeadlineMs >= elapsedAtWriteMs) {
            "elapsedDeadlineMs ($elapsedDeadlineMs) must be >= elapsedAtWriteMs ($elapsedAtWriteMs)"
        }
    }
}
