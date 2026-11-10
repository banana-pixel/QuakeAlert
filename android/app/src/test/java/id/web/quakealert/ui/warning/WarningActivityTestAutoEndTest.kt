// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-2 timer-scoping regressions for [WarningActivity.armTestAutoEnd]:
 *
 * A drill auto-end timer is scoped to the entry generation and event that armed it.
 * The production predicate [shouldAutoEndTest] refuses to end a newer pending or
 * committed entry, still ends the current test entry, and never ends a non-test entry.
 *
 * These exercise the production predicate and the production [EntryGenerationGate].
 * They do not instantiate the Activity (this JVM suite has no Robolectric); the
 * `onCreate`/`onNewIntent` arming wiring is verified by source inspection.
 */
class WarningActivityTestAutoEndTest {

    @Test
    fun `D2_oldTimerA_cannotEndPendingEntryB`() {
        val gate = EntryGenerationGate()
        val genA = gate.begin()

        // B begins while A is still displayed: the timer armed for A is now obsolete.
        val genB = gate.begin()

        assertFalse(
            "timer A must not end an entry B whose state is still pending",
            shouldAutoEndTest(
                armedGen = genA,
                currentGen = gate.currentToken(),
                displayedGen = genA,
                armedEventId = "A",
                displayedEventId = "A",
                displayedIsTest = true,
            ),
        )
        assertEquals(genB, gate.currentToken())
    }

    @Test
    fun `D2_oldTimerA_cannotEndCommittedEntryB`() {
        val gate = EntryGenerationGate()
        val genA = gate.begin()
        val genB = gate.begin()

        assertFalse(
            "timer A must not end the committed B entry",
            shouldAutoEndTest(
                armedGen = genA,
                currentGen = gate.currentToken(),
                displayedGen = genB,
                armedEventId = "A",
                displayedEventId = "B",
                displayedIsTest = true,
            ),
        )
        assertFalse(
            "even with a matching generation, the armed event must match the display",
            shouldAutoEndTest(
                armedGen = genB,
                currentGen = gate.currentToken(),
                displayedGen = genB,
                armedEventId = "A",
                displayedEventId = "B",
                displayedIsTest = true,
            ),
        )
    }

    @Test
    fun `D2_currentTimerB_canStillEndCurrentTestEntryB`() {
        val gate = EntryGenerationGate()
        val genB = gate.begin()

        assertTrue(
            "the timer armed by the current test entry must still end it",
            shouldAutoEndTest(
                armedGen = genB,
                currentGen = gate.currentToken(),
                displayedGen = genB,
                armedEventId = "B",
                displayedEventId = "B",
                displayedIsTest = true,
            ),
        )
    }

    @Test
    fun `D2_testTimer_cannotEndNonTestEntry`() {
        val gate = EntryGenerationGate()
        val gen = gate.begin()

        assertFalse(
            "a drill timer must not stand down a real/non-test entry",
            shouldAutoEndTest(
                armedGen = gen,
                currentGen = gate.currentToken(),
                displayedGen = gen,
                armedEventId = "B",
                displayedEventId = "B",
                displayedIsTest = false,
            ),
        )
    }
}