// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import id.web.quakealert.domain.ActiveAlertBoard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the D9 notification alerting and update behavior in [WarningNotifier] (CKPT-T04-052).
 *
 * Verifies that:
 * - A genuinely new earthquake event configures initial alerting (onlyAlertOnce=false, attachFullScreen=true).
 * - A same-event update (PRELIM -> FINAL) sets onlyAlertOnce=true and does not attach a full-screen intent.
 * - Same-event updates retain the existing notification ID.
 * - Concurrent events obtain separate notification slots and alert independently.
 * - Stand-down (EVENT_RESOLVED) clears the slot, so any subsequent alert for that ID alerts fresh.
 */
class WarningNotifierUpdateTest {

    @Test
    fun `new event uses initial alert configuration`() {
        val board = ActiveAlertBoard()
        val eventId = "event-1"

        // Before upsert, board does not have this event
        assertNull(board.notificationIdFor(eventId))

        val params = WarningNotifier.computeAlertParams(
            board = board,
            eventId = eventId,
            canUseFullScreen = true
        )

        assertFalse("New event is not an update", params.isUpdate)
        assertFalse("New event alerts with sound and heads-up (onlyAlertOnce=false)", params.onlyAlertOnce)
        assertTrue("New event attaches full-screen intent", params.attachFullScreen)

        // Allocate slot as notify() does
        val slot = board.upsert(eventId, sounded = false)
        assertEquals(ActiveAlertBoard.BASE_NOTIFICATION_ID, slot.notificationId)
    }

    @Test
    fun `existing event update enables only-alert-once and suppresses full-screen intent`() {
        val board = ActiveAlertBoard()
        val eventId = "event-1"

        // PRELIM arrives
        val prelimSlot = board.upsert(eventId, sounded = false)
        assertNotNull(board.notificationIdFor(eventId))

        // FINAL arrives for the same event
        val params = WarningNotifier.computeAlertParams(
            board = board,
            eventId = eventId,
            canUseFullScreen = true
        )

        assertTrue("Same event is detected as an update", params.isUpdate)
        assertTrue("Update enables onlyAlertOnce to prevent heads-up resurfacing", params.onlyAlertOnce)
        assertFalse("Update does NOT attach a new full-screen intent", params.attachFullScreen)

        // Upserting during update returns the identical notification ID
        val finalSlot = board.upsert(eventId, sounded = false)
        assertEquals("Notification ID is preserved across updates", prelimSlot.notificationId, finalSlot.notificationId)
    }

    @Test
    fun `new concurrent event receives independent slot and initial alert configuration`() {
        val board = ActiveAlertBoard()

        // Event 1 arrives
        val slot1 = board.upsert("event-1", sounded = false)

        // Event 2 arrives while event 1 is active
        val params2 = WarningNotifier.computeAlertParams(
            board = board,
            eventId = "event-2",
            canUseFullScreen = true
        )

        assertFalse("Event 2 is a new independent event", params2.isUpdate)
        assertFalse("Event 2 alerts fresh (onlyAlertOnce=false)", params2.onlyAlertOnce)
        assertTrue("Event 2 attaches full-screen intent", params2.attachFullScreen)

        val slot2 = board.upsert("event-2", sounded = false)
        assertNotEquals("Different events get distinct notification slots", slot1.notificationId, slot2.notificationId)
    }

    @Test
    fun `stand-down clears slot so subsequent alert re-alerts fresh`() {
        val board = ActiveAlertBoard()
        val eventId = "event-1"

        // Event arrives and is allocated
        board.upsert(eventId, sounded = false)
        assertNotNull(board.notificationIdFor(eventId))

        // EVENT_RESOLVED clears the event
        val result = board.standDown(eventId)
        assertTrue("Stand-down removes the event", result.removedAny)
        assertNull("Event ID is cleared from board", board.notificationIdFor(eventId))

        // Subsequent alert for same ID is treated as a new alert
        val params = WarningNotifier.computeAlertParams(
            board = board,
            eventId = eventId,
            canUseFullScreen = true
        )

        assertFalse("Post-stand-down event is a fresh alert", params.isUpdate)
        assertFalse("Post-stand-down event alerts normally (onlyAlertOnce=false)", params.onlyAlertOnce)
        assertTrue("Post-stand-down event attaches full-screen intent", params.attachFullScreen)
    }

    @Test
    fun `canUseFullScreen false produces attachFullScreen false but preserves initial alerting`() {
        val board = ActiveAlertBoard()
        val eventId = "event-1"

        val params = WarningNotifier.computeAlertParams(
            board = board,
            eventId = eventId,
            canUseFullScreen = false
        )

        assertFalse("New event is not an update", params.isUpdate)
        assertFalse("New event allows heads-up alerting (onlyAlertOnce=false)", params.onlyAlertOnce)
        assertFalse("FSI is not attached when canUseFullScreen is false", params.attachFullScreen)
    }

    @Test
    fun `blank event ID is treated as new alert`() {
        val board = ActiveAlertBoard()

        val params = WarningNotifier.computeAlertParams(
            board = board,
            eventId = "",
            canUseFullScreen = true
        )

        assertFalse("Blank event is not an update", params.isUpdate)
        assertFalse("Blank event alerts normally (onlyAlertOnce=false)", params.onlyAlertOnce)
        assertTrue("Blank event attaches full-screen intent", params.attachFullScreen)
    }
}
