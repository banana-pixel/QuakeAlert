// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import id.web.quakealert.MainActivity
import id.web.quakealert.R
import id.web.quakealert.device.canPostNotifications
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.ProtectionStatus

/**
 * Posts the quiet, ongoing notification that answers "is QuakeAlert actually
 * watching?" — the question a user of an early-warning app asks after a week in
 * which nothing has happened.
 *
 * Opt-in and off by default (`AppSettingsRepository.statusNotification`): an ongoing
 * notification nobody asked for is clutter.
 *
 * **Not a foreground service, deliberately.** Keeping the socket open in one would
 * duplicate a delivery path the platform already sanctions: high-priority FCM
 * messages are exempt from Doze and arrive when the process is dead, which a held
 * socket improves on only in latency. At `targetSdk 36` the only
 * `foregroundServiceType` that would cover "keep a socket open" is `specialUse`,
 * which Google reviews case by case and rejects where a supported alternative
 * exists. So this posts a notification and nothing more — no service, no
 * `FOREGROUND_SERVICE` permission, no boot receiver. See docs/CLIENT_SPEC.md.
 *
 * It therefore reports only facts the app already holds, through
 * [ProtectionStatus], and never claims a protection it cannot provide: a revoked
 * notification grant reads as blocked, not as "Protected".
 *
 * Socket health is deliberately absent from the copy. The socket is shared
 * `WhileSubscribed` and closes once the UI goes away
 * ([id.web.quakealert.data.network.QuakeWebSocketClient.connectionState]), so a line
 * bound to it would read "offline" for a backgrounded app whose alerts arrive by
 * push exactly as designed — and subscribing here to keep it truthful would hold the
 * connection open around the clock for a shade line.
 */
object StatusNotifier {

    const val CHANNEL_ID = "quakealert_status"
    private const val NOTIFICATION_ID = 4401
    private const val SETTINGS_REQUEST_CODE = 4402
    private const val TAG = "StatusNotifier"

    /**
     * Registers the status channel. Safe to call repeatedly.
     *
     * `IMPORTANCE_MIN`, no sound and no vibration, so it collapses into the shade's
     * silent section and can never compete with [WarningNotifier.CHANNEL_ID]. Its own
     * channel also means muting the status line does not touch real warnings.
     */
    fun ensureChannel(context: Context, lang: DisplayLanguage = DisplayLanguage.EN) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            if (lang == DisplayLanguage.ID) channelNameId() else "QuakeAlert Status",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = if (lang == DisplayLanguage.ID) {
                channelDescId()
            } else {
                "A quiet, ongoing summary of whether alerts can reach you."
            }
            setShowBadge(false)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    // Indonesian branches (B2). Acuan string sistem: "Pengaturan".
    private fun channelNameId(): String = "Status QuakeAlert"
    private fun channelDescId(): String = "Ringkasan senyap yang menunjukkan apakah peringatan bisa masuk ke ponsel Anda."
    private fun openAppLabel(lang: DisplayLanguage): String =
        if (lang == DisplayLanguage.ID) openAppLabelId() else "Open QuakeAlert"
    private fun fixInSettingsLabel(lang: DisplayLanguage): String =
        if (lang == DisplayLanguage.ID) fixInSettingsLabelId() else "Fix in settings"
    private fun openAppLabelId(): String = "Buka QuakeAlert"
    private fun fixInSettingsLabelId(): String = "Perbaiki di Pengaturan"

    /**
     * Posts (or updates in place) the status notification.
     *
     * Returns false when the OS grant is missing — the one case where the app cannot
     * say it is blocked, because saying so is itself a notification.
     */
    // canPost() is the checkSelfPermission call lint asks for; it cannot see through
    // the helper.
    @SuppressLint("MissingPermission")
    fun notify(context: Context, status: ProtectionStatus, lang: DisplayLanguage = DisplayLanguage.EN): Boolean {
        ensureChannel(context, lang)
        if (!canPost(context)) {
            Log.i(TAG, "POST_NOTIFICATIONS not granted; status notification suppressed")
            return false
        }

        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openSettingsIntent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openSettings = PendingIntent.getActivity(
            context,
            SETTINGS_REQUEST_CODE + 2,
            openSettingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val body = status.lines(lang).joinToString(separator = "\n")
        val hasDegradedPermissionOrDisabled =
            !status.notificationsPermitted ||
                !status.alertsEnabled ||
                !status.fullscreenIntentGranted ||
                !status.batteryUnrestricted ||
                !status.locationPermitted
        val actionIntent = when {
            !status.notificationsPermitted -> appNotificationSettings(context)
            !status.alertsEnabled || !status.fullscreenIntentGranted || !status.batteryUnrestricted || !status.locationPermitted ->
                openSettings
            else -> null
        }
        val action = if (actionIntent != null && hasDegradedPermissionOrDisabled) {
            NotificationCompat.Action.Builder(0, fixInSettingsLabel(lang), actionIntent).build()
        } else {
            NotificationCompat.Action.Builder(0, openAppLabel(lang), open).build()
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            // Small-icon optical variant (D-029): same motif, expanded to fill
            // the status-bar glyph. Launcher/About/onboarding keep the whole
            // transparent variant (D-023).
            .setSmallIcon(R.drawable.ic_notification_small)
            .setContentTitle(status.headline(lang))
            .setContentText(status.lines(lang).first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            // Ongoing and silent: it is a place to look, never an interruption. No
            // timestamp, because "since when" is not one of the facts it reports and a
            // stale-looking clock would suggest the status itself is stale.
            // Platform note: since Android 14 (API 34) the system lets the user
            // swipe away even ongoing notifications (developer.android.com,
            // "behavior-changes-all", non-dismissible notifications) — except on
            // the lock screen and via Clear all — so a missing shade line means
            // "dismissed", never "broken". The collector re-posts on the next
            // emission (e.g. app resume); only the toggle clears by decision.
            .setOngoing(true)
            .setShowWhen(false)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            // The app's name as sub-text: on a collapsed MIN row the headline is all the
            // user sees, and "Earthquake protection active" does not say who is watching.
            .setSubText("QuakeAlert")
            .addAction(action)
            .build()

        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        return true
    }

    /**
     * The system's notification page for this app — where a revoked `POST_NOTIFICATIONS`
     * grant is restored. `APP_NOTIFICATION_SETTINGS` has existed since API 26, below
     * `minSdk`, so there is no fallback branch to write.
     */
    private fun appNotificationSettings(context: Context): PendingIntent? =
        settingsPendingIntent(
            context = context,
            requestCode = SETTINGS_REQUEST_CODE,
            intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        )

    private fun settingsPendingIntent(context: Context, requestCode: Int, intent: Intent): PendingIntent? {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = intent.resolveActivity(context.packageManager) ?: return null
        intent.setComponent(resolved)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Removes the status notification — the toggle going off, and nothing else. */
    fun clear(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /** Single source is [canPostNotifications] (D-021): runtime grant + app-level toggle. */
    private fun canPost(context: Context): Boolean = context.canPostNotifications()
}
