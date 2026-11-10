// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.device.BackgroundAlertBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide initialisation.
 *
 * Wires [BackgroundAlertBridge] to the process lifecycle so WebSocket alerts that
 * arrive while no activity is visible are raised as system notifications instead of
 * disappearing into a paused ViewModel — the failure mode where a backgrounded app
 * consumed the alert, marked dedup, and left the user with nothing on screen.
 */
class QuakeAlertApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
            BackgroundAlertBridge.onForeground()
            QuakeNetwork.from(this@QuakeAlertApp).lifecycleCoordinator.retryPendingSlotCancels()
        }

        override fun onStop(owner: LifecycleOwner) {
            BackgroundAlertBridge.onBackground()
            QuakeNetwork.from(this@QuakeAlertApp).lifecycleCoordinator.retryPendingSlotCancels()
        }
    }

    override fun onCreate() {
        super.onCreate()

        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        BackgroundAlertBridge.attach(this, appScope)

        // Touch QuakeNetwork early so its singletons (dedup, socket, coordinator) exist
        // and launch non-blocking terminal ledger startup hydration before incoming alerts arrive.
        QuakeNetwork.from(this).lifecycleCoordinator.startStartupHydration()
    }
}
