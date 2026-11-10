// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * An accepted alert snapshot holding the display-ready attributes of a quake
 * that has cleared [AlertGate] and [AlertDedup] (CKPT-T04-047).
 *
 * Distinct from [ActiveAlertBoard.Slot]: that class manages bounded notification-ID
 * slots (`4301..4303`) and mute flags, while this class carries the presentation
 * fields needed by [id.web.quakealert.ui.warning.WarningActivity] to render or
 * update the emergency card live.
 *
 * @param eventId unique quake event identifier.
 * @param eventRevision monotonic event revision (higher is news, lower is stale).
 * @param semanticRank authority rank derived via [AlertDedup.semanticRank].
 * @param intensityValue intensity label, e.g. "IV (moderate)" or "V".
 * @param locationName geocoded or declared location name.
 * @param distanceKm rounded distance in km, or null if position is unknown.
 * @param isTest true if marked as a drill test event.
 * @param isLocalWarning true if marked as an Admin Node trusted-local warning.
 * @param lang chrome language tag frozen at raise time.
 */
data class AcceptedAlert(
    val eventId: String,
    val eventRevision: Int,
    val semanticRank: Int,
    val intensityValue: String,
    val locationName: String,
    val distanceKm: Int?,
    val isTest: Boolean,
    val isLocalWarning: Boolean,
    val lang: DisplayLanguage = DisplayLanguage.EN
)

/**
 * Dedicated in-memory authoritative alert state store (CKPT-T04-047).
 *
 * The single process-wide instance lives on [id.web.quakealert.data.network.QuakeNetwork.activeAlertStore]
 * next to [AlertDedup] and [ActiveAlertBoard].
 *
 * Design and lifecycle rules:
 * - Pure Kotlin, fully unit-testable on JVM without Android dependencies.
 * - Keyed by [eventId]; supports multiple simultaneous active events.
 * - Exposes observable reactive state via [alerts] and synchronous lookup via [get].
 * - Enforces monotonic revision and semantic-rank ordering using [AlertDedup.isNewer]:
 *   higher revision or same-revision higher semantic rank updates the store;
 *   duplicate and stale updates are rejected.
 * - Does not use timestamps for ordering.
 * - Bounded coexistence: when an entry is evicted into collapsed status on [ActiveAlertBoard],
 *   its full presentation is removed from this store via [remove].
 * - On stand-down, [retainAll] synchronizes the store with [ActiveAlertBoard.fullEntries].
 * - Process-lifetime: wiped on process death, identical to [AlertDedup] and [ActiveAlertBoard].
 */
class ActiveAlertStore(
    private val coordinatorLock: Any? = null,
) {

    private val _alerts = MutableStateFlow<Map<String, AcceptedAlert>>(emptyMap())

    private fun checkLockOwnership() {
        val lock = coordinatorLock ?: return
        check(Thread.holdsLock(lock)) {
            "ActiveAlertStore mutation must occur while holding coordinatorLock"
        }
    }

    /** Observable live map of event IDs to their latest accepted presentation snapshot. */
    val alerts: StateFlow<Map<String, AcceptedAlert>> = _alerts.asStateFlow()

    /** Number of active presentation entries currently held. */
    val size: Int get() = _alerts.value.size

    /** Synchronous lookup for a specific event ID. */
    fun get(eventId: String): AcceptedAlert? = _alerts.value[eventId]

    /** All currently held alert snapshots in unspecified order. */
    fun all(): List<AcceptedAlert> = _alerts.value.values.toList()

    /**
     * Replaces the entire presentation map with an already-computed immutable map under [coordinatorLock].
     */
    internal fun replaceSnapshotLocked(nextAlerts: Map<String, AcceptedAlert>) {
        checkLockOwnership()
        _alerts.value = nextAlerts
    }

    /**
     * Records [alert] if it is new for [alert.eventId] or newer than the stored
     * entry according to [AlertDedup.isNewer].
     *
     * Returns true if the store was updated, false if rejected as duplicate or stale.
     */
    fun record(alert: AcceptedAlert): Boolean {
        checkLockOwnership()
        require(alert.eventId.isNotBlank()) { "eventId must be non-blank" }
        var updated = false
        _alerts.update { current ->
            val existing = current[alert.eventId]
            if (existing != null && !AlertDedup.isNewer(
                    incomingRevision = alert.eventRevision,
                    incomingRank = alert.semanticRank,
                    currentRevision = existing.eventRevision,
                    currentRank = existing.semanticRank
                )
            ) {
                return@update current
            }
            updated = true
            current + (alert.eventId to alert)
        }
        return updated
    }

    /**
     * Removes the alert entry for [eventId], if present.
     */
    fun remove(eventId: String) {
        checkLockOwnership()
        if (eventId.isBlank()) return
        _alerts.update { current ->
            if (!current.containsKey(eventId)) current else current - eventId
        }
    }

    /**
     * Retains only the alerts whose event IDs are in [liveEventIds].
     * Synchronizes with the full uncollapsed entries on [ActiveAlertBoard].
     */
    fun retainAll(liveEventIds: Set<String>) {
        checkLockOwnership()
        _alerts.update { current ->
            current.filterKeys { it in liveEventIds }
        }
    }
}
