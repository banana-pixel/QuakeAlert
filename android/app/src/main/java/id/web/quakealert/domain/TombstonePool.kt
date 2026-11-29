// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * An event tombstone entry. Does NOT store `isTest` to prevent any contradiction
 * with the owning [TombstonePool].
 */
data class TombstoneEntry(
    val eventId: String,
    val deadline: DeadlineRecord,
) {
    init {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
    }
}

sealed interface PutResult {
    data class Inserted(val entry: TombstoneEntry) : PutResult
    data class Updated(val entry: TombstoneEntry) : PutResult
    data class Evicted(val inserted: TombstoneEntry, val evicted: TombstoneEntry) : PutResult
}

/**
 * Bounded, FIFO insertion-ordered pool of terminal earthquake event tombstones.
 * Prunes expired entries on access and extends the saturation horizon on unexpired eviction.
 *
 * Thread-safety contract (CKPT-T04-058 R1):
 * This class is NOT thread-safe. All operations — including read methods ([size], [isSaturated],
 * [saturationDeadlineMs], [contains], [get]) that invoke [pruneExpired] — mutate internal state
 * and require external synchronization under `coordinatorLock`.
 */
class TombstonePool(
    val capacity: Int,
    private val clock: ClockSource,
    val horizonMs: Long = TERMINAL_HORIZON_MS,
) {
    init {
        require(capacity > 0) { "capacity must be > 0: $capacity" }
        require(horizonMs > 0L) { "horizonMs must be > 0: $horizonMs" }
    }

    // Insertion-ordered (accessOrder = false): FIFO among remaining unexpired entries.
    private val entries = LinkedHashMap<String, TombstoneEntry>()

    var satRecord: DeadlineRecord? = null
        private set

    fun pruneExpired(snap: ClockSnapshot = clock.snapshot()): Int {
        var removed = 0
        val iter = entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next().value
            val normalized = normalizeRecord(item.deadline, snap, horizonMs)
            if (normalized == null) {
                iter.remove()
                removed++
            } else if (normalized != item.deadline) {
                entries[item.eventId] = item.copy(deadline = normalized)
            }
        }
        satRecord = satRecord?.let { normalizeRecord(it, snap, horizonMs) }
        return removed
    }

    fun size(snap: ClockSnapshot = clock.snapshot()): Int {
        pruneExpired(snap)
        return entries.size
    }

    fun isSaturated(snap: ClockSnapshot = clock.snapshot()): Boolean {
        pruneExpired(snap)
        return satRecord != null
    }

    fun saturationDeadlineMs(snap: ClockSnapshot = clock.snapshot()): Long? {
        pruneExpired(snap)
        return satRecord?.elapsedDeadlineMs
    }

    fun contains(eventId: String, snap: ClockSnapshot = clock.snapshot()): Boolean {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        return get(eventId, snap) != null
    }

    fun get(eventId: String, snap: ClockSnapshot = clock.snapshot()): TombstoneEntry? {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneExpired(snap)
        return entries[eventId]
    }

    fun extendSaturation(evictedDeadline: DeadlineRecord, snap: ClockSnapshot = clock.snapshot()) {
        satRecord = mergeDeadlineRecords(
            preferredOnTie = evictedDeadline,
            other = satRecord,
            current = snap,
            horizonMs = horizonMs,
        )
    }

    fun put(
        eventId: String,
        deadline: DeadlineRecord,
        snap: ClockSnapshot = clock.snapshot(),
    ): PutResult {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneExpired(snap)

        val normIncoming = normalizeRecord(deadline, snap, horizonMs)
        val existing = entries[eventId]
        if (existing != null) {
            val merged = mergeDeadlineRecords(
                preferredOnTie = existing.deadline,
                other = normIncoming,
                current = snap,
                horizonMs = horizonMs,
            ) ?: existing.deadline
            val stickyCarry = existing.deadline.carryUsed || (normIncoming?.carryUsed == true)
            val winningDeadline = if (merged.carryUsed == stickyCarry) {
                merged
            } else {
                merged.copy(carryUsed = true)
            }
            val updated = TombstoneEntry(eventId, winningDeadline)
            entries[eventId] = updated
            return PutResult.Updated(updated)
        }

        val validIncoming = normIncoming
            ?: throw IllegalArgumentException("Cannot insert an already-expired DeadlineRecord: $deadline at $snap")

        val newEntry = TombstoneEntry(eventId, validIncoming)
        if (entries.size >= capacity) {
            val oldestKey = entries.keys.first()
            val evicted = checkNotNull(entries.remove(oldestKey)) {
                "oldestKey $oldestKey missing from TombstonePool entries"
            }
            extendSaturation(evicted.deadline, snap)
            entries[eventId] = newEntry
            return PutResult.Evicted(inserted = newEntry, evicted = evicted)
        }

        entries[eventId] = newEntry
        return PutResult.Inserted(newEntry)
    }

    fun remove(eventId: String, snap: ClockSnapshot = clock.snapshot()): TombstoneEntry? {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneExpired(snap)
        return entries.remove(eventId)
    }
}
