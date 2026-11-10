// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * Remembers which alerts this process has already acted on.
 *
 * The two delivery channels overlap by design: an alert arrives over the WebSocket
 * *and* as an FCM push, and the socket also replays its last frame to every new
 * subscriber. Without a shared memory of what has been handled, one earthquake
 * launches the full-screen activity twice and restarts a siren the user just
 * silenced.
 *
 * Process-lifetime, deliberately not persisted: after a restart the app has no
 * siren running and no activity showing, so re-acting on a still-recent alert is
 * the correct behaviour rather than a duplicate.
 *
 * Thread-safe — the FCM service delivers on a binder thread while the socket
 * delivers on an IO dispatcher.
 */
class AlertDedup(
    private val coordinatorLock: Any? = null,
) {

    private val seen = LinkedHashMap<String, Entry>()

    private fun checkLockOwnership() {
        val lock = coordinatorLock ?: return
        check(Thread.holdsLock(lock)) {
            "AlertDedup access must occur while holding coordinatorLock"
        }
    }

    /**
     * Records [message] and reports whether it carries actionable news.
     *
     * A frame with no `event_id` has no usable key — those always count as new. Since
     * server Phase 3 every frame carries one, including an advisory; before it,
     * advisories carried an empty id, and that older behaviour is the reason this
     * branch exists rather than an assertion. It is safe either way because an
     * advisory only updates a banner; it never starts a siren or an activity.
     *
     * A *lower* `event_revision` for a key already seen is suppressed as well, not
     * just an exact repeat. The two channels are unordered relative to each other —
     * an FCM copy of revision 2 can arrive after the socket delivered revision 3 —
     * and acting on the older frame would re-raise a state the event has already left.
     *
     * A *newer* revision is news. So is a legitimate same-revision escalation: the
     * production PRELIM and the Admin FINAL that follows it are both
     * `EARTHQUAKE_ALERT` for the same `event_id` and can carry the same revision,
     * because FINAL adds authority rather than a new event revision. An equal
     * revision therefore still counts as new when the semantic state or the
     * trusted-local authority strengthens. That update must reach the existing
     * notification instead of being mistaken for a repeat; an exact duplicate —
     * same revision, state and authority — stays suppressed.
     *
     * Revision 0 means the server did not say, which is every pre-Phase-3 frame, so
     * it must keep behaving exactly as before: first frame wins, repeats suppressed.
     */
    fun markIfNew(message: WsAlertMessage): Boolean {
        checkLockOwnership()
        val key = key(message) ?: return true
        synchronized(seen) {
            val previous = seen[key]
            if (previous != null && !isNewer(message, previous)) return false
            seen[key] = Entry(
                timestampMs = message.timestampMs,
                revision = message.eventRevision,
                rank = semanticRank(message)
            )
            // Bounded so a long-lived process cannot grow this without limit; the
            // oldest insertion is the least likely to be re-delivered.
            while (seen.size > MAX_ENTRIES) {
                val oldest = seen.keys.firstOrNull() ?: break
                seen.remove(oldest)
            }
            return true
        }
    }

    /**
     * [markIfNew] for a frame whose distance/user gate has already run.
     *
     * A gate-rejected frame was not acted on, so it must not be remembered as
     * handled. Marking before the gate is what allowed one out-of-range copy to
     * suppress a later legitimate copy of the same event at the same revision.
     * Every raise path passes the gate verdict here.
     */
    fun markIfNewAfterGate(message: WsAlertMessage, shouldAlarm: Boolean): Boolean {
        checkLockOwnership()
        if (!shouldAlarm) return false
        return markIfNew(message)
    }

    /**
     * Whether [message] has already been recorded, without recording it. Follows the
     * same revision rule as [markIfNew]: a newer revision of a known event has NOT
     * been seen, nor has a legitimate same-revision escalation.
     */
    fun hasSeen(message: WsAlertMessage): Boolean {
        checkLockOwnership()
        val key = key(message) ?: return false
        return synchronized(seen) {
            val previous = seen[key] ?: return@synchronized false
            !isNewer(message, previous)
        }
    }

    /**
     * Replaces the internal dedup map with an already-computed map under [coordinatorLock].
     */
    internal fun replaceEntriesLocked(entries: Map<String, Pair<Long, Pair<Int, Int>>>) {
        checkLockOwnership()
        synchronized(seen) {
            seen.clear()
            for ((k, v) in entries) {
                seen[k] = Entry(timestampMs = v.first, revision = v.second.first, rank = v.second.second)
            }
        }
    }

    /**
     * Records a validated dedup key/timestamp/revision/rank under [coordinatorLock]
     * using the same monotonic [isNewer] ordering and [MAX_ENTRIES] eviction as [markIfNew].
     */
    internal fun recordEntryLocked(key: String, timestampMs: Long, revision: Int, rank: Int): Boolean {
        checkLockOwnership()
        synchronized(seen) {
            val previous = seen[key]
            if (previous != null && !isNewer(revision, rank, previous.revision, previous.rank)) {
                return false
            }
            seen[key] = Entry(timestampMs = timestampMs, revision = revision, rank = rank)
            while (seen.size > MAX_ENTRIES) {
                val oldest = seen.keys.firstOrNull() ?: break
                seen.remove(oldest)
            }
            return true
        }
    }

    /**
     * Returns an immutable copy of all current dedup entries under [coordinatorLock].
     */
    internal fun snapshotEntriesLocked(): Map<String, Entry> {
        checkLockOwnership()
        synchronized(seen) {
            return LinkedHashMap(seen)
        }
    }

    /**
     * Whether [message] is newer than the [previous] entry for the same key.
     *
     * Revision is the primary ordering: higher is news and lower is stale. Only an
     * equal, non-zero revision falls through to the semantic rank, so the pre-Phase-3
     * revision-less behaviour stays first-wins.
     */
    private fun isNewer(message: WsAlertMessage, previous: Entry): Boolean =
        isNewer(message.eventRevision, semanticRank(message), previous.revision, previous.rank)

    /**
     * Keyed on type as well as `event_id`: an `EVENT_RESOLVED` shares its event id
     * with the `EARTHQUAKE_ALERT` it clears, and treating the all-clear as a
     * duplicate of the alarm would leave the red screen up forever.
     */
    private fun key(message: WsAlertMessage): String? =
        message.eventId.takeIf { it.isNotBlank() }?.let { "${message.type.name}:$it" }

    /**
     * What is remembered per key. The revision is what makes an out-of-order
     * re-delivery distinguishable from news; [rank] keeps the stronger claim of a
     * same-revision PRELIM→FINAL update. The timestamp is kept for the same
     * diagnostic reason it always was.
     */
    internal data class Entry(val timestampMs: Long, val revision: Int, val rank: Int)

    companion object {
        const val MAX_ENTRIES = 64

        /**
         * How strong a claim this frame makes about the same event, used only to tell a
         * same-revision escalation from a duplicate. State dominates authority, and
         * trusted-local authority is an increment on top of either state.
         *
         * This is what makes the settled PRELIM→FINAL sequence rank upward without a new
         * wire field: PRELIM is `UNCONFIRMED` without authority, the Admin FINAL is
         * `UNCONFIRMED` with trusted-local authority, and a network FINAL is `CONFIRMED`.
         */
        fun semanticRank(message: WsAlertMessage): Int =
            semanticRank(message.eventState, message.trustedLocal)

        fun semanticRank(eventState: EventState?, trustedLocal: Boolean): Int {
            val stateRank = when (eventState) {
                EventState.UNCONFIRMED -> 1
                EventState.CONFIRMED -> 2
                EventState.RESOLVED, EventState.CANCELLED -> 3
                null -> 0
            }
            return stateRank * 2 + if (trustedLocal) 1 else 0
        }

        /**
         * Whether an incoming (revision, semanticRank) is newer than the current entry.
         *
         * Revision is the primary ordering: higher is news and lower is stale. Only an
         * equal, non-zero revision falls through to the semantic rank, so the pre-Phase-3
         * revision-less behaviour stays first-wins.
         */
        fun isNewer(incomingRevision: Int, incomingRank: Int, currentRevision: Int, currentRank: Int): Boolean {
            if (incomingRevision != currentRevision) {
                return incomingRevision > currentRevision
            }
            if (incomingRevision == 0) return false
            return incomingRank > currentRank
        }
    }
}
