// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * One-line, privacy-safe log wording for every raise-path outcome (D-019,
 * U-013).
 *
 * A single factory so the three raise paths (push service, foreground socket
 * ViewModel, background socket bridge) describe the same outcome the same way,
 * and so the wording itself is unit-testable: logcat output cannot be asserted
 * from a JVM test, but these pure strings can — including the privacy property
 * that matters, that no line can carry coordinates or a precise distance.
 *
 * Inputs are deliberately narrow: an opaque `event_id`, enum/boolean outcomes.
 * There is no parameter that could smuggle a position in, which is what makes
 * "never raw coordinates" structural rather than a review-time promise. The
 * distance-bearing [AlertDecision] stays at the call site; only its [reason]
 * enum name crosses into a log line.
 */
object RaiseOutcomeLog {

    /** An alert was raised on screen; whether its siren started. */
    fun shown(eventId: String, sirenStarted: Boolean): String =
        "raise $eventId shown (siren=${if (sirenStarted) "started" else "not-started"})"

    /** The distance gate kept an alert off the emergency screen. */
    fun gatedOut(eventId: String, reason: AlertGateReason): String =
        "raise $eventId gated-out (${reason.name}); not raising"

    /** A duplicate delivery was suppressed; the original raise stands. */
    fun duplicateSuppressed(eventId: String): String =
        "raise $eventId duplicate-suppressed; original stands"

    /** The emergency notification was posted to the shade (stamped legacy twin of [notificationPostedAt]). */
    fun notificationPosted(eventId: String): String =
        "notification posted for $eventId"

    /**
     * A frame arrived too late to act on. [validityDeclared] distinguishes the
     * D-018 sender-declared expiry from the legacy recent-window expiry, so a
     * reader can tell which rule fired without any timestamp arithmetic.
     */
    fun expired(eventId: String, validityDeclared: Boolean): String =
        if (validityDeclared) "raise $eventId expired sender-validity; not raising"
        else "raise $eventId outside recent window; not raising"

    /**
     * A newer event took focus while these older ids stay live (D-020,
     * U-011). All ids traverse; the newest keeps the siren, the rest persist
     * silently. No position, no count arithmetic beyond the ids themselves.
     */
    fun superseded(newId: String, stillLiveIds: List<String>): String =
        "raise $newId sounding; still live silent: ${stillLiveIds.joinToString(",")}"

    /**
     * A live event lost its full representation to the cap (D-020). Its
     * identity is retained for stand-down matching and the "+N more" count —
     * this line is the proof it was counted, not dropped.
     */
    fun collapsedIntoCount(evictedId: String): String =
        "event $evictedId collapsed into count; identity retained for stand-down"

    /**
     * A stand-down promoted another live event to selected (D-020). Rendered
     * silently by contract — this line exists so the promotion is observable
     * without ever starting a siren for it.
     */
    fun promotedSilent(promotedId: String): String =
        "event $promotedId promoted to selected (silent; no siren)"

    // ------------------------------------------------------------------
    // Latency stamps (research instrumentation; no decision logic reads
    // these). Every stamp carries its own wall-clock epoch-ms value so the
    // chain of args is correlatable offline; the functions stay pure
    // (callers capture System.currentTimeMillis()) and position-free — the
    // same structural guarantee the D-019 lines above get from their narrow
    // inputs. All numbers are integers, so no decimal-degree-looking value
    // can ever appear in a stamp line.
    // ------------------------------------------------------------------

    /**
     * A frame entered a raise path. [channel] is a fixed provenance tag, not
     * free text: "fcm" (push service entry), "ws" (foreground socket) or
     * "ws-bg" (background socket bridge). [payloadTsMs] is the frame's own
     * declared event time (`WsAlertMessage.timestampMs`); the printed age is
     * [stMs] minus it, so server-side backlog and clock skew both surface in
     * the same number — a stamp records, it does not diagnose.
     */
    fun frameArrived(eventId: String, channel: String, payloadTsMs: Long, stMs: Long): String =
        "frame $eventId via $channel st=$stMs ts=$payloadTsMs age=${stMs - payloadTsMs}ms"

    /**
     * The gate approved the alarm. The suppress side keeps [gatedOut]; this is
     * its proceed-side twin, so the verdict instant is stamped whichever way
     * the gate decides.
     */
    fun gatePassed(eventId: String, reason: AlertGateReason, stMs: Long): String =
        "gate $eventId verdict=alarm ($reason) st=$stMs"

    /** The emergency notification reached the shade, stamped. */
    fun notificationPostedAt(eventId: String, stMs: Long): String =
        "notification posted for $eventId st=$stMs"

    /** The full-screen alert is on top, stamped (FS-show). */
    fun fullscreenShown(eventId: String, stMs: Long): String =
        "fullscreen shown for $eventId st=$stMs"

    /** The siren tone actually began (idempotent no-ops emit nothing). */
    fun sirenStarted(eventId: String, stMs: Long): String =
        "siren started for $eventId st=$stMs"

    /**
     * The siren stopped, with why it stopped. [playedMs] is the sounding
     * duration when the sender can know it (it includes muted-but-prepared
     * time, which the cause name says); negative means unknown, and the
     * number is then omitted rather than printed as a fake measurement.
     */
    fun sirenEnded(eventId: String, cause: String, playedMs: Long, stMs: Long): String =
        if (playedMs >= 0) "siren ended for $eventId cause=$cause played=${playedMs}ms st=$stMs"
        else "siren ended for $eventId cause=$cause st=$stMs"
}
