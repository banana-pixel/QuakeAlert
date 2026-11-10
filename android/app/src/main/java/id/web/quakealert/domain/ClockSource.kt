// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * Atomic pairing of monotonic elapsed time and kernel boot count.
 * Pure Kotlin — zero Android dependencies.
 */
data class ClockSnapshot(
    val elapsedRealtimeMs: Long,
    val bootCount: Int,
) {
    init {
        require(elapsedRealtimeMs >= 0L) { "elapsedRealtimeMs must be >= 0: $elapsedRealtimeMs" }
        require(bootCount >= -1) { "bootCount must be >= -1: $bootCount" }
    }
}

/**
 * Source of monotonic time and boot count for the domain layer.
 */
fun interface ClockSource {
    fun snapshot(): ClockSnapshot
}
