// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import id.web.quakealert.domain.ClockSnapshot
import id.web.quakealert.domain.ClockSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D-2 absolute-deadline regressions for [WarningActivity]'s drill auto-end timer.
 *
 * The production [TestAutoEndTimer] is driven by the real production
 * [shouldAutoEndTest] predicate and [EntryGenerationGate]; only the coroutine
 * scheduler and monotonic clock are injected. The Activity itself is not
 * instantiated (this JVM suite has no Robolectric); `onCreate`/`onNewIntent`
 * arming is verified by inspection.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WarningActivityTestAutoEndDeadlineTest {

    /**
     * Mirrors the Activity's state: the gate is the entry generation, the display
     * fields are the committed `state`/`displayedEntryGen`, and the timer's
     * monotonic clock is the test scheduler's virtual time.
     */
    private class Harness(
        private val scheduler: TestCoroutineScheduler,
        scope: CoroutineScope,
    ) {
        val gate = EntryGenerationGate()
        var displayedGen: Int = 0
            private set
        var displayedId: String = ""
            private set
        var displayedIsTest: Boolean = false
            private set
        val expiredAt = mutableListOf<Long>()

        val timer = TestAutoEndTimer(
            scope = scope,
            clock = ClockSource { ClockSnapshot(elapsedRealtimeMs = scheduler.currentTime, bootCount = 0) },
            durationMs = WarningActivity.TEST_AUTO_END_MS,
            canEnd = { eventId, armedGen ->
                shouldAutoEndTest(
                    armedGen = armedGen,
                    currentGen = gate.currentToken(),
                    displayedGen = displayedGen,
                    armedEventId = eventId,
                    displayedEventId = displayedId,
                    displayedIsTest = displayedIsTest,
                )
            },
            onExpired = { expiredAt.add(scheduler.currentTime) },
        )

        fun startTest(eventId: String): Int = commit(eventId, isTest = true)

        fun commit(eventId: String, isTest: Boolean): Int {
            val gen = gate.begin()
            show(gen, eventId, isTest)
            timer.arm(gen, eventId, isTest)
            return gen
        }

        fun commitExisting(gen: Int, eventId: String, isTest: Boolean) {
            show(gen, eventId, isTest)
            timer.arm(gen, eventId, isTest)
        }

        /** Simulates a stale previously-armed timer whose re-arm was skipped. */
        fun show(gen: Int, eventId: String, isTest: Boolean) {
            displayedGen = gen
            displayedId = eventId
            displayedIsTest = isTest
        }

        fun beginPending(): Int = gate.begin()

        fun advance(ms: Long) {
            scheduler.advanceTimeBy(ms)
            scheduler.runCurrent()
        }
    }

    @Test
    fun `D2_sameEventRearm_preservesOriginalDeadline`() = runTest {
        val h = Harness(testScheduler, this)
        h.startTest("A") // t=0, deadline t=60_000

        h.advance(30_000L) // t=30_000
        val secondGen = h.gate.begin()
        h.commitExisting(secondGen, "A", isTest = true)

        h.advance(29_999L) // t=59_999
        assertTrue("re-arm must not push A past its original deadline", h.expiredAt.isEmpty())
        h.advance(1L) // t=60_000
        assertEquals(listOf(60_000L), h.expiredAt)
    }

    @Test
    fun `D2_deadlineExpiredWhilePending_sameEventCommitEndsImmediately`() = runTest {
        val h = Harness(testScheduler, this)
        h.startTest("A") // deadline t=60_000
        h.advance(30_000L)

        val pendingGen = h.beginPending() // duplicate entry begins at t=30_000
        h.advance(30_000L) // t=60_000: stale generation must not end it
        assertTrue(
            "a pending newer entry must not be ended by the old timer",
            h.expiredAt.isEmpty(),
        )

        h.advance(1_000L) // t=61_000, still pending
        h.commitExisting(pendingGen, "A", isTest = true)
        assertEquals(
            "the retained expired deadline must end A immediately on commit",
            listOf(61_000L),
            h.expiredAt,
        )
    }

    @Test
    fun `D2_differentTestEvent_getsFreshDeadline`() = runTest {
        val h = Harness(testScheduler, this)
        h.startTest("A") // A deadline t=60_000

        h.advance(30_000L)
        h.commit("B", isTest = true) // B deadline t=90_000

        h.advance(30_000L) // t=60_000, A's old deadline
        assertTrue("A's deadline must not fire for B", h.expiredAt.isEmpty())
        h.advance(29_999L) // t=89_999
        assertTrue(h.expiredAt.isEmpty())
        h.advance(1L) // t=90_000
        assertEquals(listOf(90_000L), h.expiredAt)
    }

    @Test
    fun `D2_oldTimerForA_cannotTerminateB`() = runTest {
        val h = Harness(testScheduler, this)
        val genA = h.startTest("A") // A timer remains scheduled for t=60_000
        h.advance(10_000L)

        // B commits, but deliberately skip re-arming so A's stale timer is what fires.
        val genB = h.gate.begin()
        h.show(genB, "B", isTest = true)

        h.advance(50_000L) // t=60_000: A's stale timer fires
        assertTrue("A's old timer must not end B", h.expiredAt.isEmpty())
        assertFalse(
            "generation/event guard must reject the stale timer",
            shouldAutoEndTest(
                armedGen = genA,
                currentGen = h.gate.currentToken(),
                displayedGen = h.displayedGen,
                armedEventId = "A",
                displayedEventId = h.displayedId,
                displayedIsTest = h.displayedIsTest,
            ),
        )
    }

    @Test
    fun `D2_nonTestCommit_clearsTestTimerAndDeadline`() = runTest {
        val h = Harness(testScheduler, this)
        h.startTest("A") // deadline t=60_000

        h.advance(30_000L)
        h.commit("R", isTest = false) // clears A's timer/deadline

        h.advance(90_000L) // t=120_000: nothing may fire
        assertTrue("non-test commit must clear A's timer", h.expiredAt.isEmpty())

        // A later test of the same event ID must get a brand-new lifetime, proving the
        // old deadline was cleared rather than merely masked by the generation guard.
        h.advance(10_000L) // t=130_000
        h.commit("A", isTest = true) // new deadline t=190_000
        h.advance(59_999L)
        assertTrue(h.expiredAt.isEmpty())
        h.advance(1L)
        assertEquals(listOf(190_000L), h.expiredAt)
    }

    @Test
    fun `D2_repeatedNonReplacingIntents_cannotIndefinitelyExtendLifetime`() = runTest {
        val h = Harness(testScheduler, this)
        h.startTest("A") // deadline t=60_000

        repeat(10) {
            h.advance(5_000L) // t=5_000 .. 50_000
            val gen = h.gate.begin()
            h.commitExisting(gen, "A", isTest = true)
        }

        h.advance(10_000L) // t=60_000
        assertEquals(listOf(60_000L), h.expiredAt)
    }
}