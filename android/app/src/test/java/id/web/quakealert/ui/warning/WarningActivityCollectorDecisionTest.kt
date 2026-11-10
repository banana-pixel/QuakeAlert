// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-2 collector-decision regressions for [WarningActivity]:
 *
 * - `observeStandDown()`'s `EVENT_RESOLVED` collector captures its target event and the
 *   displayed entry generation before `ensureHydrated()` / `persistTerminalLedgerBounded()`
 *   suspend, and only finishes a presentation that still belongs to that target.
 * - the reactive `terminalEventIds` collector only finishes a settled entry, never one
 *   whose newer `onNewIntent` is still between [EntryGenerationGate.begin] and its state
 *   commit. The committing entry rechecks the terminal set explicitly so a publication
 *   inside that window is not lost.
 *
 * These exercise the production decision helpers ([resolveStandDownTarget],
 * [shouldFinishAfterEventResolved], [shouldFinishFromTerminal]) and the production
 * [EntryGenerationGate] suspend/resume ordering. They do not instantiate the Activity
 * (this JVM suite has no Robolectric); the collector wiring itself is verified by
 * inspection.
 */
class WarningActivityCollectorDecisionTest {

    @Test
    fun `D2_eventResolvedForA_suspended_thenBCommits_doesNotFinishB`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = EntryGenerationGate()
        val hydration = CompletableDeferred<Unit>()
        val finished = mutableListOf<String>()

        var displayedGen = gate.begin() // onCreate establishes A
        var displayedId = "A"

        // EVENT_RESOLVED collector for A: capture, then suspend inside ensureHydrated().
        launch(dispatcher) {
            val target = resolveStandDownTarget("A", displayedId)
            val resolvedGen = displayedGen
            hydration.await()
            if (shouldFinishAfterEventResolved(
                    resolvedGen = resolvedGen,
                    currentGen = gate.currentToken(),
                    displayedGen = displayedGen,
                    displayedEventId = displayedId,
                    targetEventId = target,
                )
            ) {
                finished.add(target)
            }
        }
        testScheduler.runCurrent()
        assertEquals("resolve must be suspended before finishing", emptyList<String>(), finished)

        // While A's resolve is suspended, onNewIntent(B) commits B as the displayed entry.
        displayedGen = gate.begin()
        displayedId = "B"

        hydration.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(
            "a stale resolve for A must not finish the newer B entry",
            emptyList<String>(),
            finished,
        )
    }

    @Test
    fun `D2_blankAllClear_capturedTargetA_beforeBBecomesOnlyLive_stillTargetsA`() {
        val gate = EntryGenerationGate()
        var displayedId = "A"
        val genA = gate.begin()

        // Decision and capture happen before ensureHydrated() suspends.
        val target = resolveStandDownTarget(messageEventId = "", displayedEventId = displayedId)
        val resolvedGen = genA

        // During the suspension B becomes the only live/displayed event.
        displayedId = "B"
        val genB = gate.begin()

        assertEquals("blank all-clear must stand down the captured event A", "A", target)
        assertFalse("the captured target must never become B", target == displayedId)
        assertFalse(
            "the old all-clear must not close B",
            shouldFinishAfterEventResolved(
                resolvedGen = resolvedGen,
                currentGen = gate.currentToken(),
                displayedGen = genB,
                displayedEventId = displayedId,
                targetEventId = target,
            ),
        )
    }

    @Test
    fun `D2_terminalPublicationForA_duringBPending_doesNotFinishB_andBIsStillChecked`() {
        val gate = EntryGenerationGate()
        val genA = gate.begin()
        val displayedGenBeforeBCommit = genA
        val displayedIdBeforeBCommit = "A"

        // B has begun (entryGate advanced) but has not committed its state yet.
        val genB = gate.begin()
        assertFalse(
            "terminal publication for A must not close B while B's entry is pending",
            shouldFinishFromTerminal(
                displayedGen = displayedGenBeforeBCommit,
                currentGen = gate.currentToken(),
                displayedEventId = displayedIdBeforeBCommit,
                terminalIds = setOf("A"),
            ),
        )

        // B commits and rechecks the terminal set explicitly.
        assertFalse(
            "A's terminal publication must not close the committed B entry",
            shouldFinishFromTerminal(
                displayedGen = genB,
                currentGen = gate.currentToken(),
                displayedEventId = "B",
                terminalIds = setOf("A"),
            ),
        )
        assertTrue(
            "the committed entry still gets its own terminal check",
            shouldFinishFromTerminal(
                displayedGen = genB,
                currentGen = gate.currentToken(),
                displayedEventId = "B",
                terminalIds = setOf("A", "B"),
            ),
        )
    }

    @Test
    fun `D2_genuinelyTerminalCurrentEntry_stillFinishes`() {
        val gate = EntryGenerationGate()
        val gen = gate.begin()

        assertTrue(
            "a terminal publication for the settled displayed entry still closes it",
            shouldFinishFromTerminal(
                displayedGen = gen,
                currentGen = gate.currentToken(),
                displayedEventId = "A",
                terminalIds = setOf("A"),
            ),
        )
        assertTrue(
            "a scoped resolve for the displayed entry still closes it",
            shouldFinishAfterEventResolved(
                resolvedGen = gen,
                currentGen = gate.currentToken(),
                displayedGen = gen,
                displayedEventId = "A",
                targetEventId = "A",
            ),
        )
        assertFalse(
            "a terminal publication for a different event must not close this one",
            shouldFinishFromTerminal(
                displayedGen = gen,
                currentGen = gate.currentToken(),
                displayedEventId = "A",
                terminalIds = setOf("B"),
            ),
        )
    }
}