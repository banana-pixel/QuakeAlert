// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import id.web.quakealert.device.openFullscreenIntentSettings
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import id.web.quakealert.ui.addsensor.AddSensorViewModel
import id.web.quakealert.ui.addsensor.AddSensorWizardDialog
import id.web.quakealert.domain.resolveDisplayLanguage
import id.web.quakealert.ui.main.MainScreen
import id.web.quakealert.ui.onboarding.OnboardingScreen
import id.web.quakealert.ui.theme.BackgroundGradientBottom

/**
 * Application entry point that gates the UI behind the onboarding flag. It reads
 * the persisted state from [AppViewModel] and shows either the onboarding flow
 * or the main app.
 *
 * The two destinations cross-fade via [AnimatedContent] (a fade-through, per
 * Rule D) so the transition from onboarding to [MainScreen] is smooth. Both
 * branches sit on the shared dark [BackgroundGradientBottom] surface and own
 * their own window insets, so there is no status-bar/inset flicker across the
 * swap. While the flag is still loading, a neutral background is held to avoid a
 * flash of the wrong screen.
 */
@Composable
fun AppRoot(
    modifier: Modifier = Modifier,
    viewModel: AppViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // Every resume is a chance for the stored position to have gone stale, and the
    // process-start check alone misses an app that was simply left in the background.
    // Placed on the root rather than in a tab so it covers onboarding too, and nothing
    // is needed on the way out. ON_RESUME (not ON_START): the runtime-permission
    // dialog only pauses the activity, so an ON_START-only read keeps a stale
    // notificationsPermitted=false that the next collector emission re-posts as
    // "blocked" (D-021).
    LifecycleResumeEffect(Unit) {
        viewModel.onAppForegrounded()
        onPauseOrDispose { }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BackgroundGradientBottom)
    ) {
        AnimatedContent(
            targetState = uiState,
            transitionSpec = {
                fadeIn(tween(300)).togetherWith(fadeOut(tween(300)))
            },
            label = "AppRootTransition"
        ) { state ->
            when (state) {
                is AppUiState.Loading -> Box(modifier = Modifier.fillMaxSize())

                is AppUiState.Ready -> {
                    if (state.onboardingCompleted) {
                        // A modal, not a destination: MainScreen stays composed
                        // underneath so the wizard's scrim dims the screen the user
                        // launched it from, exactly like every other overlay here.
                        var showAddSensor by rememberSaveable { mutableStateOf(false) }
                        val appLang by viewModel.displayLang.collectAsStateWithLifecycle()
                        val recommendedUpdate by viewModel.recommendedUpdate.collectAsStateWithLifecycle()
                        val showFullscreenBanner by viewModel.showFullscreenIntentBanner.collectAsStateWithLifecycle()
                        val context = LocalContext.current
                        val uriHandler = LocalUriHandler.current
                        val openUpdateUrl: (String) -> Unit = remember(uriHandler) {
                            { url -> runCatching { uriHandler.openUri(url) } }
                        }
                        val openFullscreenSettings: () -> Unit = remember(context) {
                            { context.openFullscreenIntentSettings() }
                        }
                        MainScreen(
                            modifier = Modifier.fillMaxSize(),
                            lang = appLang,
                            onAddSensor = { showAddSensor = true },
                            recommendedUpdate = recommendedUpdate,
                            onOpenUpdateUrl = openUpdateUrl,
                            onDismissUpdate = viewModel::dismissRecommendedUpdate,
                            showFullscreenBanner = showFullscreenBanner,
                            onEnableFullscreenAlerts = openFullscreenSettings,
                            onDismissFullscreenBanner = viewModel::dismissFullscreenIntentBanner
                        )
                        if (showAddSensor) {
                            val wizard: AddSensorViewModel = viewModel()
                            val wizardState by wizard.state.collectAsStateWithLifecycle()
                            val wizardLang by wizard.displayLang.collectAsStateWithLifecycle()
                            val dismissWizard = {
                                showAddSensor = false
                                // Activity scoped, so without this the next open
                                // resumes a session whose secret can no longer be read.
                                wizard.reset()
                            }
                            AddSensorWizardDialog(
                                state = wizardState,
                                lang = wizardLang,
                                onDismiss = dismissWizard,
                                onStartClicked = wizard::onStartClicked,
                                onSyncLocationClick = wizard::onSyncLocationClicked,
                                onMapPinMoved = wizard::onMapPinMoved,
                                onLocationNameChanged = wizard::onLocationNameChanged,
                                onLocationContinue = wizard::onLocationContinue,
                                onSecretRevealed = wizard::onSecretRevealed,
                                onCopySecret = wizard::onCopySecret,
                                onCredentialsContinue = wizard::onCredentialsContinue,
                                onRescanNetworks = wizard::onRescanNetworks,
                                onNetworkSelected = wizard::onNetworkSelected,
                                onPasswordChanged = wizard::onPasswordChanged,
                                onWlanContinue = wizard::onWlanContinue,
                                onCheckNow = wizard::onCheckNow,
                                onBack = { wizard.onBack(dismissWizard) },
                                onExitCancelled = wizard::onExitCancelled,
                                onRequestExit = { wizard.requestExit(dismissWizard) }
                            )
                        }
                    } else {
                        OnboardingScreen(
                            modifier = Modifier.fillMaxSize(),
                            // No preference exists yet pre-onboarding: the system
                            // locale decides (best practice for a global app).
                            lang = resolveDisplayLanguage(null),
                            onFinish = viewModel::completeOnboarding
                        )
                    }
                }
            }
        }
    }
}
