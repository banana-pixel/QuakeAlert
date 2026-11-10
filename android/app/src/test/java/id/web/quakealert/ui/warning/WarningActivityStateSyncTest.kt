// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import id.web.quakealert.domain.AcceptedAlert
import id.web.quakealert.domain.ActiveAlertBoard
import id.web.quakealert.domain.ActiveAlertStore
import id.web.quakealert.domain.AlertDedup
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.EventState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests state synchronization rules between [ActiveAlertStore], [ActiveAlertBoard],
 * and the [WarningUiState.ActiveAlert] presentation model used by [WarningActivity]
 * (CKPT-T04-047).
 */
class WarningActivityStateSyncTest {

    private fun initialPrelimState(eventId: String = "event-1") = WarningUiState.ActiveAlert(
        eventId = eventId,
        intensityValue = "IV",
        distanceKm = 10,
        locationName = "Bandung",
        isTest = false,
        isLocalWarning = false,
        isMuted = false,
        isSosLightOn = false,
        isSosLightUnavailable = false,
        extraActiveCount = 0
    )

    private fun alert(
        eventId: String = "event-1",
        revision: Int = 1,
        semanticRank: Int = 2,
        intensityValue: String = "IV",
        locationName: String = "Bandung",
        distanceKm: Int? = 10,
        isTest: Boolean = false,
        isLocalWarning: Boolean = false,
        lang: DisplayLanguage = DisplayLanguage.EN
    ) = AcceptedAlert(
        eventId = eventId,
        eventRevision = revision,
        semanticRank = semanticRank,
        intensityValue = intensityValue,
        locationName = locationName,
        distanceKm = distanceKm,
        isTest = isTest,
        isLocalWarning = isLocalWarning,
        lang = lang
    )

    private fun finalAcceptedAlert(eventId: String = "event-1") = AcceptedAlert(
        eventId = eventId,
        eventRevision = 1,
        semanticRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = true),
        intensityValue = "V",
        locationName = "Bandung",
        distanceKm = 9,
        isTest = false,
        isLocalWarning = true,
        lang = DisplayLanguage.EN
    )

    @Test
    fun `same-event PRELIM to FINAL updates visible state`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard()
        board.upsert("event-1", sounded = true)

        var state = initialPrelimState("event-1")
        assertFalse(state.isLocalWarning)
        assertEquals("IV", state.intensityValue)

        val finalAlert = finalAcceptedAlert("event-1")
        store.record(finalAlert)

        val latest = store.get(state.eventId)
        assertNotNull(latest)
        state = state.copy(
            intensityValue = latest!!.intensityValue,
            distanceKm = latest.distanceKm,
            locationName = latest.locationName,
            isTest = latest.isTest,
            isLocalWarning = latest.isLocalWarning,
            extraActiveCount = board.extraActiveCount(),
            isMuted = state.isMuted || board.isMuted(state.eventId)
        )

        assertTrue("Visual alert updated to Local Warning", state.isLocalWarning)
        assertEquals("V", state.intensityValue)
        assertEquals(9, state.distanceKm)
    }

    @Test
    fun `user mute survives the presentation update`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard()
        board.upsert("event-1", sounded = true)

        var state = initialPrelimState("event-1")

        // User mutes the alert during PRELIM
        board.setMuted("event-1", true)
        state = state.copy(isMuted = true)
        assertTrue(state.isMuted)

        // FINAL arrives
        store.record(finalAcceptedAlert("event-1"))
        val latest = store.get(state.eventId)!!

        state = state.copy(
            intensityValue = latest.intensityValue,
            distanceKm = latest.distanceKm,
            locationName = latest.locationName,
            isTest = latest.isTest,
            isLocalWarning = latest.isLocalWarning,
            extraActiveCount = board.extraActiveCount(),
            isMuted = state.isMuted || board.isMuted(state.eventId)
        )

        assertTrue("Mute remains preserved across FINAL update", state.isMuted)
    }

    @Test
    fun `different event ID cannot overwrite current active card`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard()
        board.upsert("event-1", sounded = true)

        var state = initialPrelimState("event-1")
        store.record(alert(eventId = "event-1", intensityValue = "IV"))

        // A second different event arrives
        board.upsert("event-2", sounded = false)
        val alertB = alert(
            eventId = "event-2",
            revision = 1,
            semanticRank = 2,
            intensityValue = "VI",
            locationName = "Jakarta",
            distanceKm = 100,
            isTest = false,
            isLocalWarning = false
        )
        store.record(alertB)

        // Synchronization logic for event-1
        val myAlert = store.get(state.eventId)
        state = if (myAlert != null) {
            state.copy(
                intensityValue = myAlert.intensityValue,
                extraActiveCount = board.extraActiveCount()
            )
        } else {
            state.copy(
                extraActiveCount = board.extraActiveCount()
            )
        }

        assertEquals("event-1", state.eventId)
        assertEquals("IV", state.intensityValue)
        assertEquals("Bandung", state.locationName)
        assertEquals("Extra active count reflects second quake", 1, state.extraActiveCount)
    }

    @Test
    fun `activity recreation restores latest in-memory event state over stale intent`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard()
        board.upsert("event-1", sounded = true)

        // Store already holds the updated FINAL
        store.record(finalAcceptedAlert("event-1"))

        // Simulating recreation: intent extras still have stale PRELIM
        val intentFallback = initialPrelimState("event-1")
        assertEquals("IV", intentFallback.intensityValue)
        assertFalse(intentFallback.isLocalWarning)

        // Activity.onCreate logic: resolve from store if available
        val latest = store.get(intentFallback.eventId)
        val state = if (latest != null) {
            intentFallback.copy(
                intensityValue = latest.intensityValue,
                distanceKm = latest.distanceKm,
                locationName = latest.locationName,
                isTest = latest.isTest,
                isLocalWarning = latest.isLocalWarning,
                extraActiveCount = board.extraActiveCount(),
                isMuted = board.isMuted(latest.eventId)
            )
        } else {
            intentFallback
        }

        assertTrue("Recreated state restored FINAL local warning", state.isLocalWarning)
        assertEquals("V", state.intensityValue)
    }

    @Test
    fun `EVENT_RESOLVED stand-down clears the store entry`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard()
        board.upsert("event-1", sounded = true)
        store.record(finalAcceptedAlert("event-1"))
        assertNotNull(store.get("event-1"))

        // Stand-down
        board.standDown("event-1")
        store.retainAll(board.fullEntries().map { it.eventId }.toSet())

        assertNull("Event-1 cleared from store on stand-down", store.get("event-1"))
        assertEquals(0, store.size)
    }
}
