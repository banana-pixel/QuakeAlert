// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the behavior of [ActiveAlertStore] (CKPT-T04-047).
 *
 * Verifies atomic updates, monotonic ordering matching [AlertDedup], rejection of
 * duplicate and stale revisions, legacy revision-zero first-wins, multi-event
 * coexistence, eviction synchronization, and concurrency resilience.
 */
class ActiveAlertStoreTest {

    private fun alert(
        eventId: String = "event-1",
        revision: Int = 1,
        semanticRank: Int = 2,
        intensityValue: String = "IV (moderate)",
        locationName: String = "Bandung, West Java",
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

    private fun prelim(eventId: String = "event-1") = alert(
        eventId = eventId,
        revision = 1,
        semanticRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = false),
        intensityValue = "IV",
        isLocalWarning = false
    )

    private fun adminFinal(eventId: String = "event-1") = alert(
        eventId = eventId,
        revision = 1,
        semanticRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = true),
        intensityValue = "V",
        isLocalWarning = true
    )

    @Test
    fun `PRELIM to same-revision higher semantic-rank FINAL updates stored entry`() {
        val store = ActiveAlertStore()

        assertTrue("PRELIM is accepted", store.record(prelim()))
        assertEquals("IV", store.get("event-1")?.intensityValue)
        assertFalse(store.get("event-1")?.isLocalWarning ?: true)

        assertTrue("Same-revision Admin FINAL is accepted as authority escalation", store.record(adminFinal()))
        val stored = store.get("event-1")
        assertNotNull(stored)
        assertEquals("V", stored?.intensityValue)
        assertTrue("Local warning flag updated to true", stored?.isLocalWarning ?: false)
        assertEquals(3, stored?.semanticRank)
    }

    @Test
    fun `duplicate FINAL is rejected and returns false`() {
        val store = ActiveAlertStore()
        assertTrue(store.record(prelim()))
        assertTrue(store.record(adminFinal()))

        assertFalse("Duplicate FINAL is rejected", store.record(adminFinal()))
        assertEquals("V", store.get("event-1")?.intensityValue)
    }

    @Test
    fun `stale revision is rejected`() {
        val store = ActiveAlertStore()
        assertTrue(store.record(alert(revision = 2, semanticRank = 4, intensityValue = "Rev2")))

        assertFalse("Revision 1 is rejected after revision 2", store.record(alert(revision = 1, semanticRank = 4, intensityValue = "Rev1")))
        assertEquals("Rev2", store.get("event-1")?.intensityValue)
        assertEquals(2, store.get("event-1")?.eventRevision)
    }

    @Test
    fun `legacy revision-zero first-wins behavior is preserved`() {
        val store = ActiveAlertStore()
        assertTrue(store.record(alert(revision = 0, semanticRank = 2, intensityValue = "First")))

        assertFalse("Second revision-zero frame is rejected even with higher rank", store.record(alert(revision = 0, semanticRank = 4, intensityValue = "Second")))
        assertEquals("First", store.get("event-1")?.intensityValue)
    }

    @Test
    fun `multiple event IDs coexist without overwriting each other`() {
        val store = ActiveAlertStore()

        assertTrue(store.record(alert(eventId = "quake-A", intensityValue = "IV")))
        assertTrue(store.record(alert(eventId = "quake-B", intensityValue = "V")))
        assertTrue(store.record(alert(eventId = "quake-C", intensityValue = "VI")))

        assertEquals(3, store.size)
        assertEquals("IV", store.get("quake-A")?.intensityValue)
        assertEquals("V", store.get("quake-B")?.intensityValue)
        assertEquals("VI", store.get("quake-C")?.intensityValue)
    }

    @Test
    fun `removing one event preserves other coexisting events`() {
        val store = ActiveAlertStore()
        store.record(alert(eventId = "quake-A"))
        store.record(alert(eventId = "quake-B"))

        store.remove("quake-A")

        assertEquals(1, store.size)
        assertNull(store.get("quake-A"))
        assertNotNull(store.get("quake-B"))
    }

    @Test
    fun `retainAll correctly removes resolved and collapsed events`() {
        val store = ActiveAlertStore()
        store.record(alert(eventId = "quake-A"))
        store.record(alert(eventId = "quake-B"))
        store.record(alert(eventId = "quake-C"))

        // ActiveAlertBoard keeps only A and C
        store.retainAll(setOf("quake-A", "quake-C"))

        assertEquals(2, store.size)
        assertNotNull(store.get("quake-A"))
        assertNull(store.get("quake-B"))
        assertNotNull(store.get("quake-C"))
    }

    @Test
    fun `concurrent updates cannot regress a newer accepted revision`() = runBlocking {
        val store = ActiveAlertStore()
        val newer = alert(revision = 3, semanticRank = 4, intensityValue = "Newer")
        val older = alert(revision = 2, semanticRank = 4, intensityValue = "Older")

        // Record newer first
        store.record(newer)

        // Blast older in concurrent coroutines
        val jobs = List(20) {
            launch(Dispatchers.Default) {
                store.record(older)
            }
        }
        jobs.forEach { it.join() }

        assertEquals(3, store.get("event-1")?.eventRevision)
        assertEquals("Newer", store.get("event-1")?.intensityValue)
    }

    @Test
    fun `active count and coexistence remains consistent with three-slot board policy`() {
        val store = ActiveAlertStore()
        val board = ActiveAlertBoard(maxFull = 3)

        val events = listOf("e1", "e2", "e3", "e4")
        for (id in events) {
            val slot = board.upsert(id, sounded = false)
            if (slot.collapsedId != null) {
                store.remove(slot.collapsedId)
            }
            store.record(alert(eventId = id))
        }

        // e1 was evicted into collapsedIds by board.upsert
        assertEquals(3, store.size)
        assertNull(store.get("e1"))
        assertNotNull(store.get("e2"))
        assertNotNull(store.get("e3"))
        assertNotNull(store.get("e4"))
        assertEquals(store.all().map { it.eventId }.toSet(), board.fullEntries().map { it.eventId }.toSet())
    }
}
