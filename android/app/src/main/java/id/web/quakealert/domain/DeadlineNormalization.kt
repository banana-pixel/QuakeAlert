// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

internal fun saturatingAdd(baseMs: Long, deltaMs: Long): Long {
    require(baseMs >= 0L && deltaMs > 0L) { "Invalid operands: baseMs=$baseMs, deltaMs=$deltaMs" }
    return if (Long.MAX_VALUE - baseMs < deltaMs) Long.MAX_VALUE else baseMs + deltaMs
}

/**
 * Normalizes a persisted [DeadlineRecord] into the timeline of [current].
 * Follows CKPT-T04-058 D3 reboot and carry semantics:
 *  - Same boot: returns [record] if nowElapsedMs < elapsedDeadlineMs, else null (expired).
 *  - Verified reboot (record.bootCount != current.bootCount, both != -1):
 *      if carryUsed == true, returns null (exhausted);
 *      if carryUsed == false, grants one post-reboot carry of [horizonMs] with carryUsed = true.
 *  - Unverified boot (current.bootCount == -1 || record.bootCount == -1):
 *      if nowElapsedMs < record.elapsedAtWriteMs (monotonic regression proves reboot):
 *          if carryUsed == true, returns null;
 *          if carryUsed == false, grants one post-reboot carry with carryUsed = true;
 *      else if nowElapsedMs < record.elapsedDeadlineMs: returns copy with current.bootCount;
 *      else returns null.
 */
fun normalizeRecord(
    record: DeadlineRecord,
    current: ClockSnapshot,
    horizonMs: Long = TERMINAL_HORIZON_MS,
): DeadlineRecord? {
    require(horizonMs > 0L) { "horizonMs must be > 0: $horizonMs" }
    val nowElapsedMs = current.elapsedRealtimeMs
    val currentBootCount = current.bootCount

    // Case 1: Verified same boot
    if (currentBootCount != -1 && record.bootCount != -1 && record.bootCount == currentBootCount) {
        return if (nowElapsedMs < record.elapsedDeadlineMs) record else null
    }

    // Case 2: Verified reboot
    if (currentBootCount != -1 && record.bootCount != -1 && record.bootCount != currentBootCount) {
        if (record.carryUsed) return null
        return DeadlineRecord(
            bootCount = currentBootCount,
            elapsedAtWriteMs = nowElapsedMs,
            elapsedDeadlineMs = saturatingAdd(nowElapsedMs, horizonMs),
            carryUsed = true,
        )
    }

    // Case 3: Unverified boot (currentBootCount == -1 || record.bootCount == -1)
    if (nowElapsedMs < record.elapsedAtWriteMs) {
        // Monotonic regression proves a reboot occurred
        if (record.carryUsed) return null
        return DeadlineRecord(
            bootCount = currentBootCount,
            elapsedAtWriteMs = nowElapsedMs,
            elapsedDeadlineMs = saturatingAdd(nowElapsedMs, horizonMs),
            carryUsed = true,
        )
    }

    if (nowElapsedMs < record.elapsedDeadlineMs) {
        return record.copy(bootCount = currentBootCount)
    }

    return null
}

/**
 * Whole-record merge in [current]'s normalized elapsed domain.
 * Merges entire [DeadlineRecord] objects, never mixing individual fields.
 * Tie-break when elapsedDeadlineMs are equal:
 *  1. Prefer `carryUsed == true` (preserves conservative reboot-carry state).
 *  2. If `carryUsed` is equal, prefer [preferredOnTie] (disk in disk-vs-mem merges, existing in put).
 */
fun mergeDeadlineRecords(
    preferredOnTie: DeadlineRecord?,
    other: DeadlineRecord?,
    current: ClockSnapshot,
    horizonMs: Long = TERMINAL_HORIZON_MS,
): DeadlineRecord? {
    val normPref = preferredOnTie?.let { normalizeRecord(it, current, horizonMs) }
    val normOther = other?.let { normalizeRecord(it, current, horizonMs) }
    if (normPref == null) return normOther
    if (normOther == null) return normPref

    return when {
        normPref.elapsedDeadlineMs > normOther.elapsedDeadlineMs -> normPref
        normOther.elapsedDeadlineMs > normPref.elapsedDeadlineMs -> normOther
        normPref.carryUsed != normOther.carryUsed -> if (normPref.carryUsed) normPref else normOther
        else -> normPref
    }
}
