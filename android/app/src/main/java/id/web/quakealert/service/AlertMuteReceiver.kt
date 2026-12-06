// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import id.web.quakealert.data.network.QuakeNetwork

/**
 * Silences the active alert siren when the user taps the notification's "Mute"
 * action or dismisses the heads-up notification.
 */
class AlertMuteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_MUTE_SIREN) return
        val eventId = intent.getStringExtra(EXTRA_EVENT_ID).orEmpty()
        val appContext = context.applicationContext
        val network = QuakeNetwork.from(appContext)
        if (eventId.isNotBlank()) {
            network.lifecycleCoordinator.mute(eventId)
        }
        network.alertSiren.mute()
    }

    companion object {
        const val ACTION_MUTE_SIREN = "id.web.quakealert.ACTION_MUTE_SIREN"
        const val EXTRA_EVENT_ID = "extra_event_id"

        fun createMutePendingIntent(
            context: Context,
            eventId: String,
            requestCode: Int,
        ): PendingIntent? = runCatching {
            val intent = Intent(context, AlertMuteReceiver::class.java).apply {
                action = ACTION_MUTE_SIREN
                putExtra(EXTRA_EVENT_ID, eventId)
            }
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull()
    }
}
