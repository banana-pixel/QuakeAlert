// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.device

import android.content.Context
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.domain.AlertGate
import kotlinx.coroutines.flow.first
import id.web.quakealert.domain.AlertDecision
import id.web.quakealert.domain.AlertType
import id.web.quakealert.domain.RaiseOutcomeLog
import id.web.quakealert.domain.WsAlertMessage
import id.web.quakealert.domain.resolveDisplayLanguage
import id.web.quakealert.domain.standDownCopyFor
import id.web.quakealert.service.WarningNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * App-scoped collector for WebSocket alerts that raises **system notifications**
 * when no activity is visible to show the in-app alert.
 *
 * Why this exists: before this class, an EARTHQUAKE_ALERT arriving while the app was
 * backgrounded-but-alive had two dead ends. The paused [WarningActivity] collected it
 * into ViewModel state nobody could see (and marked it handled in the shared
 * [id.web.quakealert.domain.AlertDedup]), and the FCM copy that arrived seconds later
 * was then suppressed as a duplicate — so the user never heard about the quake at all.
 * MIUI-class devices made this worse by muting the siren of a backgrounded app.
 *
 * The fix keeps one dedup authority but adds a second *delivery* surface:
 *
 *  - When an activity is RESUMED (foreground), nothing changes: the existing
 *    ViewModel/Activity path shows the in-app alert, marks dedup, and this collector
 *    stays silent for that frame.
 *  - When NO activity is RESUMED (backgrounded, screen off, swiped away), the WS path
 *    hands the frame here instead: once the distance gate agrees, dedup is marked (so
 *    the later FCM copy is still suppressed), and the emergency notification is posted
 *    — full-screen intent, HIGH-importance channel — exactly as the FCM path would have.
 *
 * EVENT_RESOLVED cancels the posted notification regardless of foreground state, so
 * an all-clear received while backgrounded clears what the background alert posted.
 *
 * Foreground detection uses [androidx.lifecycle.ProcessLifecycleOwner] rather than
 * activity callbacks: a paused MainActivity with no other resumed activity means the
 * user cannot see any in-app alert, which is precisely when a system notification is
 * required.
 */
object BackgroundAlertBridge {

    private const val TAG = "BackgroundAlertBridge"

    /**
     * Whether any activity is currently at least STARTED — i.e. something on screen
     * can render the in-app alert. Maintained by [attach] via lifecycle events.
     */
    @Volatile
    var foreground: Boolean = true
        private set

    fun onForeground() {
        foreground = true
    }

    fun onBackground() {
        foreground = false
    }

    /**
     * Event ids this bridge has already raised **from the background** — i.e. events
     * whose full-screen snapshot is this bridge's product, not the foreground
     * ViewModel's (D4-1).
     *
     * Why the set exists: the foreground gate below assumes "foreground frames are
     * the existing path's job". That assumption breaks for one exact topology — the
     * process is foreground *only* because the full-screen `WarningActivity` this
     * bridge launched via its notification is on screen, and that activity is a
     * static snapshot whose only socket collector handles `EVENT_RESOLVED` alone
     * (ui/warning/WarningActivity.observeStandDown). A same-event authority update
     * (PRELIM→FINAL, same revision) arriving in that state would otherwise be
     * dropped by every subscriber: the gate here, the resolve-only collector there,
     * and a ViewModel that does not exist because the Warning tab was never opened.
     * The set lets exactly those frames fall through to the ordinary raise chain
     * (validity → settings → gate → dedup → notify) while every other foreground
     * frame — first-raise, ViewModel-raised, anything else — keeps the existing
     * early return.
     *
     * Cleared on process death only (same lifetime as the board and the dedup): a
     * restarted process has no notification of its own live, so re-raising from
     * scratch is the documented behaviour rather than a duplicate.
     *
     * A concurrent-safe set: the collector runs on the app scope's dispatcher while
     * the lifecycle callbacks run on the main thread, and `handleConfirmedAlert`
     * (the only writer) runs on the collector's context — the set must never be the
     * reason two dispatchers disagree.
     */
    private val bridgePosted: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Whether [eventId] was bridge-posted and still holds a live notification slot. */
    private fun isBridgePostedLive(appContext: Context, eventId: String): Boolean =
        bridgePosted.contains(eventId) &&
            QuakeNetwork.from(appContext).lifecycleCoordinator.isSlotLive(eventId)

    /**
     * Subscribes the process-lifetime scope to socket alerts for the duration of the
     * app's life. Called once from Application.onCreate. Only frames received while
     * [foreground] is false produce notifications; foreground frames remain wholly
     * owned by the existing ViewModel path.
     */
    fun attach(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch {
            QuakeNetwork.from(appContext).webSocketClient.alerts.collect { message ->
                // Latency stamp (research-only): the socket frame reached the
                // process-lifetime scope; whether it acts on it depends on
                // foreground below. Same stamped shape as the other channels.
                if (!foreground) {
                    android.util.Log.i(
                        TAG,
                        RaiseOutcomeLog.frameArrived(
                            message.eventId,
                            channel = "ws-bg",
                            payloadTsMs = message.timestampMs,
                            stMs = System.currentTimeMillis()
                        )
                    )
                }
                // Foreground frames are the existing path's job — never double-notify.
                // Exception (D4-1): a same-event update for an event this bridge
                // raised from the background, whose notification slot is still live.
                // In that state the process is foreground only because the bridge's
                // full-screen activity is up; its resolve-only collector and the
                // absent ViewModel both drop EARTHQUAKE_ALERT, so without this
                // fall-through nobody processes the frame. The frame still runs the
                // full raise chain below — validity, settings, gate, dedup — so an
                // expired, gated-out, unrelated, or already-handled frame is rejected
                // exactly as it would be from the background. First-raise foreground
                // handling and every ViewModel-owned event keep the early return.
                if (foreground && !isBridgePostedLive(appContext, message.eventId)) return@collect

                when (message.type) {
                    AlertType.EVENT_RESOLVED -> {
                        val network = QuakeNetwork.from(appContext)
                        val t0 = network.systemClock.snapshot().elapsedRealtimeMs
                        // C1: Ensure terminal ledger hydration gate before stand-down.
                        network.lifecycleCoordinator.ensureHydrated()
                        // All-clear cancels whatever this bridge posted; harmless if none.
                        // Pass the event_id so lifecycleCoordinator.standDown() only removes the
                        // notification it actually posted — not one from a different event.
                        network.lifecycleCoordinator.standDown(message.eventId, message.eventState)
                        WarningNotifier.stopFallbackSirenOnStandDownIfIdle(appContext)
                        val elapsed = (network.systemClock.snapshot().elapsedRealtimeMs - t0).coerceAtLeast(0L)
                        network.lifecycleCoordinator.persistTerminalLedgerBounded(elapsed)
                        // A withdrawal and an all-clear arrive as the SAME wire type and
                        // differ only in event_state, so the distinction has to be drawn
                        // here or nowhere. Logged rather than posted: this branch runs
                        // while nothing is on screen, and the user-visible wording lives
                        // on the idle banner they return to (ui.warning.WarningViewModel).
                        val copy = standDownCopyFor(message.eventState)
                        android.util.Log.i(
                            TAG,
                            "background stand-down ${message.eventId}: ${copy.title}"
                        )
                    }

                    AlertType.EARTHQUAKE_ADVISORY -> {
                        // Advisories stay banner-only by design (never wake the device),
                        // matching the FCM path's behaviour. Since server Phase 3 an
                        // advisory does not reach this bridge by FCM at all — it is
                        // WS-only, so this branch only ever sees a socket frame while the
                        // app is backgrounded, and it must stay empty for the same reason
                        // it always did: escalating an unconfirmed 1-2 node tremor to a
                        // full-screen notification is how users learn to dismiss the real
                        // thing.
                    }

                    AlertType.EARTHQUAKE_ALERT -> handleConfirmedAlert(appContext, message)
                }
            }
        }
    }

    private suspend fun handleConfirmedAlert(context: Context, message: WsAlertMessage) {
        val network = QuakeNetwork.from(context)

        // C1: Ensure terminal ledger hydration has reached its bounded outcome and
        // reconciled before admitting any background WebSocket alert.
        network.lifecycleCoordinator.ensureHydrated()

        if (!message.isActionable()) {
            android.util.Log.i(TAG, RaiseOutcomeLog.expired(message.eventId, message.validityMs > 0))
            return
        }

        // Dedup is recorded below, after the notification setting and the
        // distance gate. A frame this device cannot alarm for must not be
        // remembered as handled: doing so suppressed the later FCM/WS copy of
        // the same event at the same revision.

        val settings = id.web.quakealert.data.AppSettingsRepository(context)
        val enabled = runCatching { settings.notificationsEnabled.first() }.getOrDefault(true)
        if (!enabled) {
            android.util.Log.i(TAG, "user disabled alert notifications; not raising")
            return
        }

        // One choke point for both gates (AlertGate.decideFor): trusted-local
        // frames take the 20 km no-override gate, everything else the confirmed
        // path — the same rule as the FCM path above.
        val decision = AlertGate.decideFor(
            message = message,
            userLocation = network.sessionStore.readUserLocation()
        )

        if (!decision.shouldAlarm) {
            // D-019: event_id + gate reason only (same rule as the FCM path).
            android.util.Log.i(TAG, RaiseOutcomeLog.gatedOut(message.eventId, decision.reason))
            return
        }

        // Latency stamp (research-only): gate approved on the background
        // socket path — proceed-side twin of the gatedOut branch above.
        android.util.Log.i(
            TAG,
            RaiseOutcomeLog.gatePassed(message.eventId, decision.reason, System.currentTimeMillis())
        )

        val posted = WarningNotifier.notify(
            context,
            message,
            decision,
            resolveDisplayLanguage(runCatching { settings.language.first() }.getOrNull())
        )
        if (!posted) {
            android.util.Log.w(TAG, "background alert could not be posted (no permission or already handled)")
        } else {
            WarningNotifier.startFallbackSirenIfNeeded(context, message.eventId)
            // D4-1: remember that this bridge owns this event's notification, so a
            // same-event update arriving while the full-screen activity is foreground
            // can fall through to this same chain and update the notification in
            // place. Recorded only on a confirmed post; a failed post leaves the
            // event unowned (nothing visible to update).
            bridgePosted.add(message.eventId)
        }
    }

    /** Test seam: expose the gate decision without touching Android framework classes. */
    internal suspend fun decideForTest(
        network: QuakeNetwork,
        message: WsAlertMessage
    ): AlertDecision = AlertGate.decideFor(
        message = message,
        userLocation = network.sessionStore.readUserLocation()
    )
}
