// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the client half of the settled PRELIM→FINAL behaviour (EEW-T-04).
 *
 * The server sends both the production PRELIM and the Admin FINAL as
 * `EARTHQUAKE_ALERT` for one `event_id`. They can share a revision: the FINAL
 * adds trusted-local authority rather than a new event revision. The two cannot
 * be told apart by revision alone, and `trusted_local` alone is not a PRELIM
 * discriminator either — the state field is what makes a network FINAL
 * distinguishable from both.
 *
 * These tests drive the pure layers the three raise paths share
 * ([AlertDedup], [AlertGate], [ActiveAlertBoard]); posting itself needs the
 * Android framework and remains a device-validation item.
 */
class PrelimFinalUpdateTest {

    private fun frame(
        eventId: String = EVENT_ID,
        revision: Int = 1,
        state: EventState? = EventState.UNCONFIRMED,
        trustedLocal: Boolean = false,
        type: AlertType = AlertType.EARTHQUAKE_ALERT
    ) = WsAlertMessage(
        type = type,
        eventId = eventId,
        mmi = "V",
        intensityLabel = "strong",
        pgaGal = 180.0,
        centroidLat = -6.9175,
        centroidLon = 107.6191,
        locationName = "Bandung, West Java, ID",
        timestampMs = System.currentTimeMillis(),
        nodeCount = 3,
        eventState = state,
        eventRevision = revision,
        trustedLocal = trustedLocal
    )

    private fun prelim() = frame(state = EventState.UNCONFIRMED, trustedLocal = false)
    private fun adminFinal() = frame(state = EventState.UNCONFIRMED, trustedLocal = true)
    private fun networkFinal() = frame(state = EventState.CONFIRMED, trustedLocal = false)

    // --- same-event updates -------------------------------------------------

    @Test
    fun `a same-revision final updates the prelim and reuses its notification id`() {
        val dedup = AlertDedup()
        val board = ActiveAlertBoard()

        assertTrue("PRELIM is the first actionable frame", dedup.markIfNew(prelim()))
        val prelimSlot = board.upsert(prelim().eventId, sounded = false)

        assertTrue(
            "Admin FINAL at the same revision is an authority escalation, not a duplicate",
            dedup.markIfNew(adminFinal())
        )
        val finalSlot = board.upsert(adminFinal().eventId, sounded = false)

        assertEquals(
            "FINAL must update the existing notification, never allocate a second id",
            prelimSlot.notificationId,
            finalSlot.notificationId
        )
        assertEquals("one live event on the board", 1, board.totalActive())
    }

    @Test
    fun `ActiveAlertStore updates presentation state on same-revision final`() {
        val dedup = AlertDedup()
        val board = ActiveAlertBoard()
        val store = ActiveAlertStore()

        val prelimMsg = prelim()
        assertTrue(dedup.markIfNew(prelimMsg))
        val slot1 = board.upsert(prelimMsg.eventId, sounded = false)
        store.record(
            AcceptedAlert(
                eventId = prelimMsg.eventId,
                eventRevision = prelimMsg.eventRevision,
                semanticRank = AlertDedup.semanticRank(prelimMsg),
                intensityValue = prelimMsg.intensityLabel,
                locationName = prelimMsg.locationName,
                distanceKm = 10,
                isTest = prelimMsg.isTest,
                isLocalWarning = prelimMsg.trustedLocal
            )
        )
        assertFalse(store.get(prelimMsg.eventId)!!.isLocalWarning)

        val finalMsg = adminFinal()
        assertTrue(dedup.markIfNew(finalMsg))
        val slot2 = board.upsert(finalMsg.eventId, sounded = false)
        assertEquals(slot1.notificationId, slot2.notificationId)
        val updated = store.record(
            AcceptedAlert(
                eventId = finalMsg.eventId,
                eventRevision = finalMsg.eventRevision,
                semanticRank = AlertDedup.semanticRank(finalMsg),
                intensityValue = finalMsg.intensityLabel,
                locationName = finalMsg.locationName,
                distanceKm = 10,
                isTest = finalMsg.isTest,
                isLocalWarning = finalMsg.trustedLocal
            )
        )
        assertTrue("Store accepted authority escalation", updated)
        assertTrue("Store updated to local warning", store.get(finalMsg.eventId)!!.isLocalWarning)
    }

    @Test
    fun `an exact duplicate final is still suppressed`() {
        val dedup = AlertDedup()
        assertTrue(dedup.markIfNew(prelim()))
        assertTrue(dedup.markIfNew(adminFinal()))

        assertFalse("same revision, state and authority", dedup.markIfNew(adminFinal()))
        assertFalse("the original PRELIM is also stale now", dedup.markIfNew(prelim()))
    }

    @Test
    fun `a lower revision after a newer one is still suppressed`() {
        val dedup = AlertDedup()
        assertTrue(dedup.markIfNew(frame(revision = 2, state = EventState.CONFIRMED)))

        assertFalse(dedup.markIfNew(frame(revision = 1, state = EventState.CONFIRMED)))
        assertTrue(dedup.markIfNew(frame(revision = 3, state = EventState.CONFIRMED)))
    }

    @Test
    fun `a legitimate same-revision state update is not suppressed`() {
        val dedup = AlertDedup()
        assertTrue(dedup.markIfNew(prelim()))
        assertTrue(
            "UNCONFIRMED -> CONFIRMED at the same revision is a stronger claim",
            dedup.markIfNew(networkFinal())
        )
        assertFalse("the CONFIRMED frame repeated is a duplicate", dedup.markIfNew(networkFinal()))
    }

    @Test
    fun `hasSeen reports a same-revision escalation as not yet seen`() {
        val dedup = AlertDedup()
        dedup.markIfNew(prelim())

        assertTrue("the PRELIM itself is seen", dedup.hasSeen(prelim()))
        assertFalse("the stronger FINAL is not seen yet", dedup.hasSeen(adminFinal()))

        dedup.markIfNew(adminFinal())
        assertTrue(dedup.hasSeen(adminFinal()))
    }

    // --- gate ordering ------------------------------------------------------

    @Test
    fun `a local frame rejected by the distance gate does not poison a later valid copy`() {
        val dedup = AlertDedup()
        val message = adminFinal()

        // Same frame, same revision: first a position far outside the 20 km
        // trusted-local radius, then the position that actually applies.
        val gated = AlertGate.decideFor(message, UserLocation(latitude = 0.0, longitude = 100.0))
        assertFalse(gated.shouldAlarm)
        assertFalse(
            "a gated-out frame was not acted on and must not be recorded",
            dedup.markIfNewAfterGate(message, gated.shouldAlarm)
        )

        val allowed = AlertGate.decideFor(message, BANDUNG)
        assertTrue(allowed.shouldAlarm)
        assertTrue(
            "the later legitimate copy at the same revision must still raise",
            dedup.markIfNewAfterGate(message, allowed.shouldAlarm)
        )
    }

    @Test
    fun `a confirmed frame rejected by the distance gate does not poison a later valid copy`() {
        val dedup = AlertDedup()
        val message = prelim()

        val gated = AlertGate.decideFor(message, MEDAN)
        assertFalse(gated.shouldAlarm)
        assertFalse(dedup.markIfNewAfterGate(message, gated.shouldAlarm))

        val allowed = AlertGate.decideFor(message, BANDUNG)
        assertTrue(allowed.shouldAlarm)
        assertTrue(dedup.markIfNewAfterGate(message, allowed.shouldAlarm))
    }

    // --- foreground/background consistency ----------------------------------

    @Test
    fun `foreground and background delivery share one dedup verdict`() {
        val shared = AlertDedup()

        // WS foreground raises the PRELIM; the FCM copy seconds later is a duplicate.
        assertTrue("foreground PRELIM", shared.markIfNew(prelim()))
        assertFalse("background FCM copy", shared.markIfNew(prelim()))

        // Admin FINAL arrives while backgrounded. It is news and updates the same event;
        // a later foreground socket replay is a duplicate again.
        assertTrue("background FINAL", shared.markIfNew(adminFinal()))
        assertFalse("foreground replay of FINAL", shared.markIfNew(adminFinal()))

        // A genuinely newer revision remains news on either channel.
        assertTrue(
            "newer network CONFIRMED revision",
            shared.markIfNew(frame(revision = 2, state = EventState.CONFIRMED))
        )
    }

    private companion object {
        const val EVENT_ID = "6384a245-0000-4000-8000-000000000004"
        val BANDUNG = UserLocation(latitude = -6.9175, longitude = 107.6191)
        val MEDAN = UserLocation(latitude = 3.5952, longitude = 98.6722)
    }
}
