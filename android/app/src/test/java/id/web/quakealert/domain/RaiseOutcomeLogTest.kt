// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Raise-path log wording (D-019, U-013): every outcome carries the opaque
 * `event_id` and nothing position-derived. These tests pin both halves —
 * presence of the id and outcome, and absence of anything shaped like a
 * coordinate or a precise distance — because the privacy property is the
 * point of the decision, not a comment beside it.
 *
 * What is NOT tested here: that call sites actually call these functions.
 * That is verified by code inspection of the four call sites
 * (`WarningViewModel.raiseAlert` gated-out branch, `raise`,
 * `onAlertReceived` expiry branch, `WarningNotifier.notify` success) plus the
 * drill rig, since logcat output is not assertable from a JVM test.
 */
class RaiseOutcomeLogTest {

    private val id = "8f804561-1558-45ad-8982-1ab9193be589"

    /** No decimal-degree coordinate pattern may appear in any line. */
    private fun assertNoPosition(line: String) {
        assertFalse(
            "log line must not carry coordinates or precise distance: $line",
            Regex("-?\\d+\\.\\d+").containsMatchIn(line)
        )
    }

    @Test
    fun `shown carries id and siren outcome`() {
        val started = RaiseOutcomeLog.shown(id, sirenStarted = true)
        val muted = RaiseOutcomeLog.shown(id, sirenStarted = false)

        assertTrue(started.contains(id))
        assertTrue(muted.contains(id))
        assertNoPosition(started)
        assertNoPosition(muted)
    }

    @Test
    fun `gated-out carries id and gate reason`() {
        val line = RaiseOutcomeLog.gatedOut(id, AlertGateReason.OUTSIDE_RADIUS)

        assertTrue(line.contains(id))
        assertTrue(line.contains("OUTSIDE_RADIUS"))
        assertNoPosition(line)
    }

    @Test
    fun `gated-out never phrases distance even for a far frame`() {
        // Regression for the pre-D-019 wording ("alert <id> is <N>km away"),
        // which derived location into the log. The reason enum already says why;
        // distance adds nothing a diagnosis needs.
        val line = RaiseOutcomeLog.gatedOut("evt-far-001", AlertGateReason.OUTSIDE_RADIUS)

        assertTrue(line.contains("evt-far-001"))
        assertFalse("no distance phrasing allowed: $line", line.contains("km"))
    }

    @Test
    fun `duplicate-suppressed carries id`() {
        val line = RaiseOutcomeLog.duplicateSuppressed(id)

        assertTrue(line.contains(id))
        assertNoPosition(line)
    }

    @Test
    fun `notification posted carries id`() {
        val line = RaiseOutcomeLog.notificationPosted(id)

        assertTrue(line.contains(id))
        assertNoPosition(line)
    }

    @Test
    fun `expired distinguishes declared validity from legacy window`() {
        val declared = RaiseOutcomeLog.expired(id, validityDeclared = true)
        val legacy = RaiseOutcomeLog.expired(id, validityDeclared = false)

        assertTrue(declared.contains(id))
        assertTrue(legacy.contains(id))
        assertTrue(declared != legacy)
        assertNoPosition(declared)
        assertNoPosition(legacy)
    }

    // --- Latency stamps: same privacy property, plus stamp-only invariants ---
    // (timestamps are integers and the channel is a fixed tag, so a stamp can
    // carry time without ever carrying place).

    private fun assertTimestamp(line: String, stamp: Long) {
        assertTrue("stamp must record st=$stamp verbatim: $line", line.contains("st=$stamp"))
    }

    /** A future-dated frame (clock skew) must not break the integer-only rule. */
    private fun assertIntegerOnly(line: String) {
        assertFalse(
            "stamp line must not contain a decimal value: $line",
            line.contains('.')
        )
    }

    @Test
    fun `frameArrived stamps channel and declared age`() {
        val line = RaiseOutcomeLog.frameArrived(id, channel = "fcm", payloadTsMs = 1000L, stMs = 3750L)

        assertTrue(line.contains(id))
        assertTrue(line.contains("via fcm"))
        assertTrue(line.contains("age=2750ms"))
        assertTimestamp(line, 3750)
        assertNoPosition(line)
        assertIntegerOnly(line)
    }

    @Test
    fun `frameArrived survives future-dated frames without decimal artifacts`() {
        // Negative age is a real, deliberate case (server clock ahead of device).
        val line = RaiseOutcomeLog.frameArrived(id, channel = "ws", payloadTsMs = 5000L, stMs = 3000L)

        assertTrue(line.contains("age=-2000ms"))
        assertIntegerOnly(line)
        assertNoPosition(line)
    }

    @Test
    fun `gatePassed stamps verdict with reason name only`() {
        val line = RaiseOutcomeLog.gatePassed(id, AlertGateReason.LOCAL_WITHIN_RADIUS, 12345L)

        assertTrue(line.contains(id))
        assertTrue(line.contains("verdict=alarm"))
        assertTrue(line.contains("LOCAL_WITHIN_RADIUS"))
        assertFalse("no distance phrasing allowed: $line", line.contains("km"))
        assertTimestamp(line, 12345)
        assertNoPosition(line)
    }

    @Test
    fun `notificationPostedAt and fullscreenShown stamp the instant`() {
        val posted = RaiseOutcomeLog.notificationPostedAt(id, 100L)
        val shown = RaiseOutcomeLog.fullscreenShown(id, 200L)

        assertTrue(posted.contains(id) && shown.contains(id))
        assertTimestamp(posted, 100)
        assertTimestamp(shown, 200)
        assertNoPosition(posted)
        assertNoPosition(shown)
    }

    @Test
    fun `sirenStarted stamps begin instant`() {
        val line = RaiseOutcomeLog.sirenStarted(id, 42L)

        assertTrue(line.contains(id))
        assertTimestamp(line, 42)
        assertNoPosition(line)
    }

    @Test
    fun `sirenEnded carries cause and played duration when known`() {
        val line = RaiseOutcomeLog.sirenEnded(id, cause = "resolve", playedMs = 90_500L, stMs = 100_000L)

        assertTrue(line.contains(id))
        assertTrue(line.contains("cause=resolve"))
        assertTrue(line.contains("played=90500ms"))
        assertTimestamp(line, 100_000)
        assertIntegerOnly(line)
        assertNoPosition(line)
    }

    @Test
    fun `sirenEnded omits played rather than inventing it`() {
        val line = RaiseOutcomeLog.sirenEnded(id, cause = "activity-ended", playedMs = -1L, stMs = 777L)

        assertTrue(line.contains(id))
        assertFalse("unknown duration must be absent, not fabricated: $line", line.contains("played"))
        assertTimestamp(line, 777)
        assertNoPosition(line)
    }
}
