// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * Controllable monotonic clock for deterministic domain tests.
 */
class FakeClock(
    private var elapsedRealtimeMs: Long = 0L,
    private var bootCount: Int = 1,
) : ClockSource {

    override fun snapshot(): ClockSnapshot = ClockSnapshot(elapsedRealtimeMs, bootCount)

    fun set(elapsedMs: Long, boots: Int = bootCount) {
        require(elapsedMs >= 0L) { "elapsedMs must be >= 0: $elapsedMs" }
        require(boots >= -1) { "boots must be >= -1: $boots" }
        elapsedRealtimeMs = elapsedMs
        bootCount = boots
    }

    fun advance(deltaMs: Long) {
        require(deltaMs >= 0L) { "deltaMs must be >= 0: $deltaMs" }
        elapsedRealtimeMs += deltaMs
    }

    fun setBootCount(boots: Int) {
        require(boots >= -1) { "boots must be >= -1: $boots" }
        bootCount = boots
    }
}
