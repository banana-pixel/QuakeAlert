// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import id.web.quakealert.ui.app.AppRoot
import id.web.quakealert.ui.theme.QuakeAlertTheme

class MainActivity : ComponentActivity() {

    private var openSettingsTrigger by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            openSettingsTrigger++
        }
        enableEdgeToEdge()
        setContent {
            QuakeAlertTheme {
                // AppRoot gates the UI behind the onboarding flag, showing the
                // onboarding flow on first launch and MainScreen thereafter.
                AppRoot(
                    modifier = Modifier.fillMaxSize(),
                    openSettingsTrigger = openSettingsTrigger
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            openSettingsTrigger++
        }
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "open_settings"
    }
}

