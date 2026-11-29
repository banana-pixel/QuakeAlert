// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.mapper.toOperatorUpdateOrNull
import id.web.quakealert.data.network.mapper.toWsAlertMessageOrNull
import id.web.quakealert.domain.AlertType
import id.web.quakealert.domain.RaiseOutcomeLog
import id.web.quakealert.domain.resolveDisplayLanguage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background delivery path for earthquake alerts.
 *
 * This is the part that makes the app an early-warning system rather than a
 * dashboard: the WebSocket only carries an alert while the app is open, and an
 * earthquake does not wait for the user to open an app. The payload is data-only by
 * contract (contracts/fcm/alert_payload.json) precisely so this service is invoked
 * even when the process was killed — a `notification` block would be handled by the
 * system tray instead and never reach this code.
 *
 * The sequence is fixed and every step matters:
 *  1. parse the all-string data map into the same [WsAlertMessage] the socket
 *     produces ([toWsAlertMessageOrNull]);
 *  2. drop it if the shared [id.web.quakealert.domain.AlertDedup] has already acted
 *     on it, so a socket frame and its push copy raise one alert, not two;
 *  3. **apply [AlertGate]** — mandatory, per .clinerules/20 rule 2. The server's FCM
 *     target is a nationwide topic, so without this every device in the country
 *     sounds a siren for every tremor;
 *  4. post the full-screen notification.
 *
 * Operator announcements (`ADMIN_BROADCAST`) arrive on this same service and are
 * sorted out before any of that, onto [UpdatesNotifier]'s low-importance channel.
 * They are not alerts and share nothing with them — not the dedup key, not the gate,
 * not the channel.
 *
 * Registered in the manifest but only ever instantiated when Firebase initialised,
 * which requires an `app/google-services.json`. Without one this class is dead code
 * and the app runs WebSocket-only (docs/FIREBASE_SETUP.md).
 */
class QuakeMessagingService : FirebaseMessagingService() {

    private val network by lazy { QuakeNetwork.from(applicationContext) }

    private val settings by lazy { AppSettingsRepository(applicationContext) }

    /**
     * A rotated token, delivered whenever Firebase issues a new one — including
     * while the app is not running, which is why registration cannot live only in
     * app start.
     */
    override fun onNewToken(token: String) {
        network.applicationScope.launch {
            network.pushRegistrar.uploadToken(token)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        // Announcements are sorted out first and never reach any of the alert
        // machinery below: no dedup key shared with an event, no AlertGate, no siren.
        // The server already decided who to tell, by region
        // (server/internal/dispatch/broadcast.go).
        val update = remoteMessage.data.toOperatorUpdateOrNull()
        if (update != null) {
            // onMessageReceived runs on an FCM background thread (never the main
            // thread), so a bounded first() read for the stored language is safe.
            val lang = resolveDisplayLanguage(
                runCatching { runBlocking { settings.language.first() } }.getOrNull()
            )
            UpdatesNotifier.notify(applicationContext, update, lang)
            return
        }

        val message = remoteMessage.data.toWsAlertMessageOrNull()
        if (message == null) {
            Log.w(TAG, "push payload had no recognisable type; dropped")
            return
        }

        // Latency stamp (research-only): the push frame enters the raise path.
        // Captured BEFORE the coroutine launch so queueing delay stays inside
        // the measured span, and at the parse site so every later leg is
        // measured from here. Payload ts is the frame's declared event time,
        // not anything position-derived (D-019 holds).
        Log.i(
            TAG,
            RaiseOutcomeLog.frameArrived(
                message.eventId,
                channel = "fcm",
                payloadTsMs = message.timestampMs,
                stMs = System.currentTimeMillis()
            )
        )

        // Run bounded under an explicit PARTIAL_WAKE_LOCK before onMessageReceived returns:
        // Firebase's receiver wake lock is released as soon as this method returns, which
        // in deep sleep (Doze) can suspend the CPU before hydration/DataStore/notify finishes.
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        try {
            runBlocking {
                val completed = withTimeoutOrNull(RAISE_TIMEOUT_MS) {
                    val t0 = network.systemClock.snapshot().elapsedRealtimeMs
                    AlertRaiser.raiseAlertFrame(applicationContext, message)
                    if (message.type == AlertType.EVENT_RESOLVED) {
                        val elapsed = (network.systemClock.snapshot().elapsedRealtimeMs - t0).coerceAtLeast(0L)
                        network.lifecycleCoordinator.persistTerminalLedgerBounded(elapsed)
                    }
                    true
                }
                if (completed == null) {
                    Log.w(TAG, "push alert raise timed out after ${RAISE_TIMEOUT_MS}ms for ${message.eventId}")
                }
            }
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }
        }
    }

    private companion object {
        const val TAG = "QuakeMessaging"
        const val WAKE_LOCK_TAG = "QuakeAlert:FcmRaise"
        const val RAISE_TIMEOUT_MS = 10_000L
        const val WAKE_LOCK_TIMEOUT_MS = 12_000L
    }
}
