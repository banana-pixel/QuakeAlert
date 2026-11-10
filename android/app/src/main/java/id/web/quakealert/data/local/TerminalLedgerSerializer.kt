// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import id.web.quakealert.domain.DeadlineRecord
import id.web.quakealert.domain.IncomingFrameClassification

/**
 * A single tombstone record as persisted in [KEY_TERMINAL_ENTRIES_SET].
 *
 * @param orderIndex strictly increasing insertion order index used to restore deterministic FIFO order.
 * @param eventId exact earthquake event identifier (never trimmed or altered).
 * @param classification [IncomingFrameClassification.REAL] or [IncomingFrameClassification.TEST].
 * @param deadline indivisible monotonic deadline and reboot-carry record.
 */
data class PersistedTombstoneRecord(
    val orderIndex: Long,
    val eventId: String,
    val classification: IncomingFrameClassification,
    val deadline: DeadlineRecord,
) {
    init {
        require(orderIndex >= 0L) { "orderIndex must be >= 0: $orderIndex" }
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
    }
}

/**
 * Result of decoding a persisted set of tombstone lines from [KEY_TERMINAL_ENTRIES_SET].
 *
 * @param entries valid decoded records sorted by ascending `(orderIndex, eventId)`.
 * @param hadMalformedEntries `true` if one or more lines in the raw set failed validation and were dropped.
 */
data class LedgerParseResult(
    val entries: List<PersistedTombstoneRecord>,
    val hadMalformedEntries: Boolean,
)

/**
 * Pure Kotlin serializer for terminal ledger entries and metadata deadlines (CKPT-T04-058 D2/D4).
 *
 * Entry wire format:
 * `v1|<orderIndex>|<classification>|<bootCount>|<elapsedAtWriteMs>|<elapsedDeadlineMs>|<carryUsed>|<eventId>`
 *
 * Placing `eventId` at the 8th position and splitting with `limit = 8` guarantees that arbitrary
 * non-blank `eventId`s — including leading/trailing whitespace, pipe characters (`|`), slashes,
 * or query characters — round-trip character-for-character without corruption.
 */
object TerminalLedgerSerializer {

    private const val VERSION_PREFIX = "v1"
    private const val ENTRY_FIELD_COUNT = 8
    private const val DEADLINE_FIELD_COUNT = 5

    fun encodeEntry(record: PersistedTombstoneRecord): String {
        val d = record.deadline
        return buildString {
            append(VERSION_PREFIX).append('|')
            append(record.orderIndex).append('|')
            append(record.classification.name).append('|')
            append(d.bootCount).append('|')
            append(d.elapsedAtWriteMs).append('|')
            append(d.elapsedDeadlineMs).append('|')
            append(d.carryUsed).append('|')
            append(record.eventId)
        }
    }

    fun decodeSingleEntry(raw: String): PersistedTombstoneRecord? {
        val parts = raw.split('|', limit = ENTRY_FIELD_COUNT)
        if (parts.size != ENTRY_FIELD_COUNT) return null
        if (parts[0] != VERSION_PREFIX) return null

        val orderIndex = parts[1].toLongOrNull() ?: return null
        if (orderIndex < 0L) return null

        val classification = when (parts[2]) {
            IncomingFrameClassification.REAL.name -> IncomingFrameClassification.REAL
            IncomingFrameClassification.TEST.name -> IncomingFrameClassification.TEST
            else -> return null
        }

        val bootCount = parts[3].toIntOrNull() ?: return null
        val elapsedAtWriteMs = parts[4].toLongOrNull() ?: return null
        val elapsedDeadlineMs = parts[5].toLongOrNull() ?: return null
        val carryUsed = parseStrictBoolean(parts[6]) ?: return null
        val eventId = parts[7]
        if (eventId.isBlank()) return null

        return try {
            val deadline = DeadlineRecord(
                bootCount = bootCount,
                elapsedAtWriteMs = elapsedAtWriteMs,
                elapsedDeadlineMs = elapsedDeadlineMs,
                carryUsed = carryUsed,
            )
            PersistedTombstoneRecord(
                orderIndex = orderIndex,
                eventId = eventId,
                classification = classification,
                deadline = deadline,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun decodeEntries(rawSet: Set<String>): LedgerParseResult {
        if (rawSet.isEmpty()) {
            return LedgerParseResult(entries = emptyList(), hadMalformedEntries = false)
        }
        val valid = ArrayList<PersistedTombstoneRecord>(rawSet.size)
        var malformed = false
        for (line in rawSet) {
            val parsed = decodeSingleEntry(line)
            if (parsed == null) {
                malformed = true
            } else {
                valid.add(parsed)
            }
        }
        valid.sortWith(compareBy<PersistedTombstoneRecord> { it.orderIndex }.thenBy { it.eventId })
        return LedgerParseResult(entries = valid, hadMalformedEntries = malformed)
    }

    fun encodeDeadline(record: DeadlineRecord): String = buildString {
        append(VERSION_PREFIX).append('|')
        append(record.bootCount).append('|')
        append(record.elapsedAtWriteMs).append('|')
        append(record.elapsedDeadlineMs).append('|')
        append(record.carryUsed)
    }

    fun decodeDeadline(raw: String): DeadlineRecord? {
        val parts = raw.split('|', limit = DEADLINE_FIELD_COUNT)
        if (parts.size != DEADLINE_FIELD_COUNT) return null
        if (parts[0] != VERSION_PREFIX) return null

        val bootCount = parts[1].toIntOrNull() ?: return null
        val elapsedAtWriteMs = parts[2].toLongOrNull() ?: return null
        val elapsedDeadlineMs = parts[3].toLongOrNull() ?: return null
        val carryUsed = parseStrictBoolean(parts[4]) ?: return null

        return try {
            DeadlineRecord(
                bootCount = bootCount,
                elapsedAtWriteMs = elapsedAtWriteMs,
                elapsedDeadlineMs = elapsedDeadlineMs,
                carryUsed = carryUsed,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun parseStrictBoolean(token: String): Boolean? = when (token) {
        "true" -> true
        "false" -> false
        else -> null
    }
}
