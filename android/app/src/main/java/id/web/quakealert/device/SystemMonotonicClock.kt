// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.device

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import id.web.quakealert.domain.ClockSnapshot
import id.web.quakealert.domain.ClockSource

/**
 * Production Android [ClockSource] reading monotonic `SystemClock.elapsedRealtime()`
 * and kernel boot count from `Settings.Global.BOOT_COUNT` (CKPT-T04-058 D2/D3).
 *
 * If `Settings.Global.BOOT_COUNT` is unavailable, negative, or throws a runtime/security
 * exception, [snapshot] safely falls back to [UNAVAILABLE_BOOT_COUNT] (`-1`), triggering
 * monotonic elapsed-time regression detection in [id.web.quakealert.domain.normalizeRecord].
 */
class SystemMonotonicClock(
    private val elapsedRealtimeProvider: () -> Long,
    private val bootCountProvider: () -> Int,
) : ClockSource {

    constructor(context: Context) : this(
        elapsedRealtimeProvider = { SystemClock.elapsedRealtime() },
        bootCountProvider = { readSystemBootCount(context.applicationContext) },
    )

    override fun snapshot(): ClockSnapshot {
        val elapsedMs = elapsedRealtimeProvider().coerceAtLeast(0L)
        val rawBootCount = try {
            bootCountProvider()
        } catch (_: RuntimeException) {
            UNAVAILABLE_BOOT_COUNT
        }
        val normalizedBootCount = if (rawBootCount >= 0) rawBootCount else UNAVAILABLE_BOOT_COUNT
        return ClockSnapshot(
            elapsedRealtimeMs = elapsedMs,
            bootCount = normalizedBootCount,
        )
    }

    companion object {
        const val UNAVAILABLE_BOOT_COUNT: Int = -1

        internal fun readSystemBootCount(context: Context): Int = try {
            val value = Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.BOOT_COUNT,
                UNAVAILABLE_BOOT_COUNT,
            )
            if (value >= 0) value else UNAVAILABLE_BOOT_COUNT
        } catch (_: RuntimeException) {
            UNAVAILABLE_BOOT_COUNT
        }
    }
}
