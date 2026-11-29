// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import id.web.quakealert.R
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.mapper.intensityValueLabel
import id.web.quakealert.device.canPostNotifications
import id.web.quakealert.domain.AcceptedAlert
import id.web.quakealert.domain.ActiveAlertBoard
import id.web.quakealert.domain.AlertDecision
import id.web.quakealert.domain.AlertDedup
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.RaiseOutcomeLog
import id.web.quakealert.domain.WsAlertMessage
import id.web.quakealert.ui.warning.WarningActivity
import kotlin.math.roundToInt

/**
 * Posts the emergency notification that wakes the device, and hands it the
 * full-screen intent to [WarningActivity].
 *
 * Separate from the siren demo dialog (which only plays the tone in-app):
 * the local drill test raises through this very notifier as a marked
 * `is_test` event, and this one is insistent where a demo is dismissible.
 *
 * The caller applies [id.web.quakealert.domain.AlertGate] before reaching here —
 * this class only reports the [AlertDecision] it was given.
 */
object WarningNotifier {

    const val CHANNEL_ID = "quakealert_emergency_alerts"
    private const val TAG = "WarningNotifier"

    /**
     * Per-event live state lives on the shared coexistence board
     * ([QuakeNetwork.activeAlerts]), not here: one object-level event_id cannot
     * represent concurrent quakes. This object stays a stateless poster —
     * notification ids are allocated from the board's deterministic pool.
     */

    /**
     * The event_id selected for display, or blank when nothing is live.
     *
     * Backed by the shared coexistence board ([QuakeNetwork.activeAlerts]):
     * with several events live this is the newest sounding one, not the only
     * one. Used by tests and stand-down observers that only need to know
     * *whether* something is displayed without enumerating the board.
     */
    fun activeNotificationEventId(context: Context): String =
        QuakeNetwork.from(context).lifecycleCoordinator.activeNotificationEventId()

    /** Registers the emergency channel. Safe to call repeatedly. */
    fun ensureChannel(context: Context, lang: DisplayLanguage = DisplayLanguage.EN) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        // Name/description follow the language at creation time only: Android
        // freezes them afterwards, so switching language later does not rename
        // an existing channel (documented; reinstall picks the new label up).
        val name = if (lang == DisplayLanguage.ID) channelNameId() else "Earthquake Emergency Alerts"
        val desc = if (lang == DisplayLanguage.ID) channelDescId() else "Life-safety warnings for earthquakes near you."
        val channel = NotificationChannel(
            CHANNEL_ID,
            name,
            // IMPORTANCE_HIGH is the minimum a full-screen intent is honoured at.
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = desc
            enableVibration(true)
            enableLights(true)
            // Audible HIGH channel: makes a sound and appears as a heads-up
            // notification when unlocked. The sustained 90s siren is handled
            // separately by AlertSiren (USAGE_ALARM) in WarningActivity for the
            // locked FSI path; the notification sound is the short HUN chime
            // that makes the unlocked heads-up visible.
            lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Posts the alert through [QuakeAlertLifecycleCoordinator].
     *
     * Returns false when nothing could be posted (no `POST_NOTIFICATIONS` grant or rejected),
     * so the caller can log a delivery that the user will never see.
     */
    @SuppressLint("MissingPermission")
    fun notify(
        context: Context,
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage = DisplayLanguage.EN
    ): Boolean {
        ensureChannel(context, lang)
        return QuakeNetwork.from(context).lifecycleCoordinator.admitAndPrepareAlert(
            message = message,
            decision = decision,
            lang = lang,
        )
    }

    /**
     * Clears the emergency notification(s) on `EVENT_RESOLVED` through [QuakeAlertLifecycleCoordinator].
     */
    fun clear(
        context: Context,
        standDownEventId: String = ""
    ): ActiveAlertBoard.StandDownResult {
        return QuakeNetwork.from(context).lifecycleCoordinator.standDown(standDownEventId)
    }

    /**
     * Fallback audible siren when `USE_FULL_SCREEN_INTENT` is denied (e.g. after a sideload
     * update on Android 14+): the heads-up notification cannot auto-launch [WarningActivity],
     * so without this the 90 s `USAGE_ALARM` siren would never sound while locked/silent.
     */
    fun startFallbackSirenIfNeeded(context: Context, eventId: String) {
        if (eventId.isBlank() || canUseFullScreen(context)) return
        val appContext = context.applicationContext
        val network = QuakeNetwork.from(appContext)
        if (network.isWarningActivityActive) return
        val snap = network.lifecycleCoordinator.currentSnapshot()
        if (snap.boardState.isMuted(eventId)) return
        runOnMainThread {
            if (!network.isWarningActivityActive) {
                network.alertSiren.start()
            }
        }
    }

    /** Stops the fallback siren when the last active event stands down off-Activity. */
    fun stopFallbackSirenOnStandDownIfIdle(context: Context) {
        val network = QuakeNetwork.from(context.applicationContext)
        if (network.isWarningActivityActive) return
        if (network.lifecycleCoordinator.currentSnapshot().boardState.selectedId() == null) {
            runOnMainThread {
                if (!network.isWarningActivityActive) {
                    network.alertSiren.release()
                }
            }
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        val mainLooper = Looper.getMainLooper()
        if (Looper.myLooper() == mainLooper) {
            block()
        } else {
            Handler(mainLooper).post(block)
        }
    }

    /**
     * The one-line record kept for the status notification: what and where, no advice and
     * no distance-unknown caveat. It is read weeks later in a shade, not during shaking.
     */
    private fun summaryText(message: WsAlertMessage, distanceKm: Int?, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) return summaryTextId(message, distanceKm)
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "your area"
        // Kept distinguishable weeks later: a "Last alert" line that cannot be told
        // apart from a real one would misrepresent what the app has warned about.
        if (message.isTest) return "Drill (test alert) near $where"
        val proximity = distanceKm?.let { ", $it km away" }.orEmpty()
        // A local warning names its source (D-036): one station's report, not a
        // network-confirmed alert — the distinction must survive in the record.
        if (message.trustedLocal) return "Local Warning near $where$proximity (Admin Node)"
        return "Intensity ${message.mmi} near $where$proximity"
    }

    private fun bodyText(message: WsAlertMessage, distanceKm: Int?, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) return bodyTextId(message, distanceKm)
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "your area"
        // "Distance unknown" rather than a fabricated number — the gate fails open on
        // an unknown position, so this is a real case and not a defensive branch.
        val proximity = distanceKm?.let { "$it km away" } ?: "distance unknown"
        if (message.trustedLocal) return "Local Warning near $where ($proximity). Source: Admin Node. Drop, cover, hold on."
        return "Intensity ${message.mmi} near $where ($proximity). Drop, cover, hold on."
    }

    private fun alertTitle(message: WsAlertMessage, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) return alertTitleId(message)
        if (message.isTest) return "TEST - earthquake drill"
        if (message.trustedLocal) return "Local Warning"
        return "Earthquake detected"
    }

    // Indonesian branches (B2). Acuan BMKG: "Lindungi diri Anda!".
    private fun channelNameId(): String = "Peringatan Darurat Gempa Bumi"
    private fun channelDescId(): String = "Peringatan keselamatan jiwa untuk gempa bumi di dekat Anda."
    private fun summaryTextId(message: WsAlertMessage, distanceKm: Int?): String {
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "daerah Anda"
        if (message.isTest) return "Latihan (peringatan uji) di dekat $where"
        val proximity = distanceKm?.let { ", $it km dari Anda" }.orEmpty()
        if (message.trustedLocal) return "Peringatan Lokal di dekat $where$proximity (Admin Node)"
        return "Intensitas ${message.mmi} di dekat $where$proximity"
    }
    private fun bodyTextId(message: WsAlertMessage, distanceKm: Int?): String {
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "daerah Anda"
        val proximity = distanceKm?.let { "$it km dari Anda" } ?: "jarak tidak diketahui"
        if (message.trustedLocal) return "Peringatan Lokal di dekat $where ($proximity). Sumber: Admin Node. Menunduk, lindungi kepala, berpegangan."
        return "Intensitas ${message.mmi} di dekat $where ($proximity). Menunduk, lindungi kepala, berpegangan."
    }
    private fun alertTitleId(message: WsAlertMessage): String {
        if (message.isTest) return "UJI - latihan gempa bumi"
        if (message.trustedLocal) return "Peringatan Lokal"
        return "Gempa bumi terdeteksi"
    }

    /** Single source is [canPostNotifications] (D-021): runtime grant + app-level toggle. */
    private fun canPost(context: Context): Boolean = context.canPostNotifications()

    private fun canUseFullScreen(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return runCatching { manager.canUseFullScreenIntent() }.getOrDefault(false)
    }

    /**
     * Alerting parameters computed for an incoming alert notification (CKPT-T04-052).
     *
     * @param isUpdate true when [eventId] already holds an active notification slot on [board].
     * @param onlyAlertOnce true to prevent notification updates from re-surfacing as heads-up alerts.
     * @param attachFullScreen true if [fullScreenIntent] should be attached (new alerts only).
     */
    internal data class AlertParams(
        val isUpdate: Boolean,
        val onlyAlertOnce: Boolean,
        val attachFullScreen: Boolean
    )

    /**
     * Computes whether an incoming alert is a new event or an update to an already-active
     * notification slot, resolving alerting and full-screen intent flags (CKPT-T04-052).
     */
    internal fun computeAlertParams(
        board: ActiveAlertBoard,
        eventId: String,
        canUseFullScreen: Boolean
    ): AlertParams {
        val isUpdate = eventId.isNotBlank() && board.notificationIdFor(eventId) != null
        return AlertParams(
            isUpdate = isUpdate,
            onlyAlertOnce = isUpdate,
            attachFullScreen = !isUpdate && canUseFullScreen
        )
    }
}
