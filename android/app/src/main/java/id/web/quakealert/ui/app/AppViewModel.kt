// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.app

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.mapper.QuakeFormat
import id.web.quakealert.device.canPostNotifications
import id.web.quakealert.device.canUseFullScreenIntentCompat
import id.web.quakealert.device.hasLocationPermission
import id.web.quakealert.device.isBatteryUnrestricted
import id.web.quakealert.domain.AppUpdateInfo
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.MissingPermission
import id.web.quakealert.domain.ProtectionStatus
import id.web.quakealert.domain.SafetyPolicy
import id.web.quakealert.domain.computeMissingPermissions
import id.web.quakealert.domain.resolveDisplayLanguage
import id.web.quakealert.service.StatusNotifier
import id.web.quakealert.service.WarningNotifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Top-level UI state that gates the application entry point.
 *
 * [Loading] is held until all initial persisted startup preferences and cached
 * update metadata have resolved, so the very first rendered frame of Onboarding or
 * MainScreen appears atomically in the exact language with banners already laid out.
 */
sealed interface AppUiState {
    data object Loading : AppUiState

    data class Ready(
        val onboardingCompleted: Boolean,
        val displayLang: DisplayLanguage,
        val alertsEnabled: Boolean,
        val missingPermissions: List<MissingPermission>,
        val bannerUpdate: AppUpdateInfo?,
        val isAlarmVolumeLow: Boolean = false,
    ) : AppUiState
}

/**
 * Root ViewModel that owns the application-entry decision. It reads the
 * onboarding flag from [AppSettingsRepository] and exposes it as a [StateFlow]
 * following unidirectional data flow, and forwards [completeOnboarding] events
 * back into the repository.
 */
class AppViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val network = QuakeNetwork.from(application)

    private val repository = network.appSettings

    /** Current unit system, for the status notification's radius line. */
    private val unitSystem = MutableStateFlow(UnitSystem.METRIC)

    init {
        viewModelScope.launch {
            repository.unitSystem.collect { unitSystem.value = it }
        }
    }

    /**
     * The OS-owned facts behind readiness banners and the status notification,
     * refreshed on every resume.
     */
    private val systemState = MutableStateFlow(readSystemState(application))

    private val alarmVolumeLow = MutableStateFlow(readIsAlarmVolumeLow(application))

    private val lowVolumeDismissed = MutableStateFlow(false)

    private fun readIsAlarmVolumeLow(context: Application): Boolean {
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (max <= 0) return false
        return audioManager.getStreamVolume(AudioManager.STREAM_ALARM) * 4 < max
    }

    private fun readSystemState(context: Application) = SystemState(
        notificationsPermitted = context.canPostNotifications(),
        batteryUnrestricted = context.isBatteryUnrestricted(),
        fullscreenIntentGranted = context.canUseFullScreenIntentCompat(),
        locationPermitted = context.hasLocationPermission(),
    )

    init {
        // Push registration also runs here rather than only in `onNewToken`: a token
        // can rotate while the app is not running, and the server keeps only the last
        // one it was told about. No-ops when Firebase is not configured.
        network.pushRegistrar.register()

        // Registered up front so the channel exists (and its settings are the user's)
        // before the first alert needs it — creating a channel while posting to it
        // works, but leaves no chance to see it in system settings beforehand.
        // Labelled in the resolved language on first creation; Android freezes the
        // name afterwards, so a later language switch does not rename it (reinstall
        // does). Documented, not a defect.
        viewModelScope.launch {
            repository.language.collect { tag ->
                WarningNotifier.ensureChannel(application, resolveDisplayLanguage(tag))
            }
        }

        observeStatusNotification()
        observeRegionForWebSocket()
        observeConnectivity()
    }

    /**
     * Re-enrolls the shared WebSocket whenever the derived regional chat room
     * changes (e.g. from Onboarding, Settings sync, or background syncIfStale),
     * even if the user has never opened the Chat tab.
     */
    private fun observeRegionForWebSocket() {
        viewModelScope.launch {
            repository.regionCode
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    network.webSocketClient.reconnect()
                }
        }
    }

    private val startupPreferences =
        combine(
            repository.isOnboardingCompleted,
            repository.language,
            repository.notificationsEnabled,
        ) { onboardingCompleted, languageTag, alertsEnabled ->
            StartupPreferences(
                onboardingCompleted = onboardingCompleted,
                displayLang = resolveDisplayLanguage(languageTag),
                alertsEnabled = alertsEnabled,
            )
        }

    private val updateSnapshot =
        combine(
            network.appUpdateChecker.isHydrated,
            network.appUpdateChecker.bannerUpdate,
        ) { hydrated, banner ->
            UpdateSnapshot(hydrated = hydrated, bannerUpdate = banner)
        }

    val uiState: StateFlow<AppUiState> =
        combine(
            startupPreferences,
            systemState,
            updateSnapshot,
            combine(alarmVolumeLow, lowVolumeDismissed) { low, dismissed -> low && !dismissed },
        ) { prefs, system, update, isVolumeLow ->
            if (!update.hydrated) {
                AppUiState.Loading
            } else {
                AppUiState.Ready(
                    onboardingCompleted = prefs.onboardingCompleted,
                    displayLang = prefs.displayLang,
                    alertsEnabled = prefs.alertsEnabled,
                    missingPermissions =
                    computeMissingPermissions(
                        notificationsPermitted = system.notificationsPermitted,
                        fullscreenIntentGranted = system.fullscreenIntentGranted,
                        batteryUnrestricted = system.batteryUnrestricted,
                        locationPermitted = system.locationPermitted,
                    ),
                    bannerUpdate = update.bannerUpdate,
                    isAlarmVolumeLow = isVolumeLow,
                )
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AppUiState.Loading,
        )

    /**
     * Re-checks position staleness whenever the app comes to the foreground.
     *
     * Called from [AppRoot] on every `ON_RESUME`, not once at construction, because a
     * process that is never killed never re-checked: leave the app backgrounded across
     * a flight and the position it targets alerts with stays where you took off from
     * until Android happens to reclaim the process.
     *
     * Cheap enough to call on every resume without a guard of its own, because
     * [id.web.quakealert.data.users.UserLocationRepository.syncIfStale] already has
     * three: auto-sync must be on, the stored fix must be older than six hours, and a
     * device that has moved under a kilometre records the check without uploading. The
     * repository also serialises concurrent syncs, so a fast background/foreground flap
     * cannot produce two uploads of one fix. A failure leaves the previous position in
     * place.
     *
     * Runs on the process scope, so a rotation cannot cancel a request mid-flight.
     */
    fun onAppForegrounded() {
        // Grants and exemptions can change in system Settings while backgrounded, with
        // no OS callback; re-read all of them on every resume.
        val app = getApplication<Application>()
        systemState.value = readSystemState(app)
        alarmVolumeLow.value = readIsAlarmVolumeLow(app)

        network.applicationScope.launch {
            network.userLocationRepository.syncIfStale()
        }
        network.applicationScope.launch {
            network.appUpdateChecker.checkIfStale()
        }
    }

    /**
     * Retries stale location sync and update check if the app was opened offline
     * and stays in the foreground when connectivity returns.
     */
    private fun observeConnectivity() {
        viewModelScope.launch {
            network.networkMonitor.onlineRegained.collect {
                network.applicationScope.launch {
                    network.userLocationRepository.syncIfStale()
                }
                network.applicationScope.launch {
                    network.appUpdateChecker.checkIfStale()
                }
            }
        }
    }

    /** Opens the system Sound & Vibration settings so the user can raise alarm volume. */
    fun openAlarmVolumeSlider() {
        val app = getApplication<Application>()
        runCatching {
            app.startActivity(
                Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** Dismisses the low-volume banner for the current session only. */
    fun dismissLowVolumeBanner() {
        lowVolumeDismissed.value = true
    }

    /** Dismisses the optional update banner for [versionCode] until a newer version ships. */
    fun dismissOptionalUpdate(versionCode: Int) {
        network.appUpdateChecker.dismissOptionalUpdate(versionCode)
    }

    /** Re-enables earthquake alerts from the main-screen disabled-alerts banner. */
    fun enableAlerts() {
        repository.setNotificationsEnabled(true)
    }

    /**
     * Keeps the opt-in status notification in step with the state it reports.
     *
     * Driven from here rather than from a service, because there is no service: the
     * facts it prints all live in [AppSettingsRepository] and in two system checks, and
     * a notification is posted, not hosted. See
     * [id.web.quakealert.service.StatusNotifier] for why a foreground service would be
     * the wrong shape for this.
     *
     * The notification outlives this collector, which is the intended behaviour — a
     * posted notification survives the UI going away, and the facts it carries do not
     * change while nothing is running. The toggle going off is the only thing that
     * clears it.
     */
    private fun observeStatusNotification() {
        val context = getApplication<Application>()
        // Folded in two stages: the persisted preference facts first, then those against
        // the system grants and the last-alert record. `combine` is typed only to five
        // sources, and grouping is clearer here than an untyped vararg array anyway.
        val preferences =
            combine(
                repository.statusNotification,
                repository.notificationsEnabled,
                repository.autoSyncLocation,
                repository.lastSyncAtMs,
                repository.language,
            ) { enabled, alertsEnabled, autoSync, lastSyncAtMs, languageTag ->
                StatusPreferences(enabled, alertsEnabled, autoSync, lastSyncAtMs, languageTag)
            }
        viewModelScope.launch {
            combine(
                preferences,
                systemState,
                repository.lastAlert,
                network.networkMonitor.isOnline,
            ) { prefs, system, lastAlert, isOnline ->
                // No early-out on alertsEnabled: a switched-off app still posts its
                // status, reading "Earthquake protection disabled" — the shade line is
                // the one surface that speaks while nothing is running, and silence
                // there would look like the app died rather than like a choice. Only
                // the status-notification toggle itself clears it (D-025): it rides
                // along as the triple's third element so switching it off fires the
                // collector even when nothing else changed, and a restart while off
                // self-heals by clearing instead of re-posting.
                val lang = resolveDisplayLanguage(prefs.languageTag)
                Triple(
                    ProtectionStatus(
                        alertsEnabled = prefs.alertsEnabled,
                        notificationsPermitted = system.notificationsPermitted,
                        autoSyncEnabled = prefs.autoSyncEnabled,
                        batteryUnrestricted = system.batteryUnrestricted,
                        lastSyncLabel = prefs.lastSyncAtMs?.let { relativeLabel(it, lang) },
                        lastAlertLabel =
                        lastAlert?.let {
                            "${it.summary}, ${relativeLabel(it.atMs, lang)}"
                        },
                        radiusLabel =
                        unitSystem.value.formatDistance(
                            SafetyPolicy.ALERT_RADIUS_KM,
                        ),
                        fullscreenIntentGranted = system.fullscreenIntentGranted,
                        locationPermitted = system.locationPermitted,
                        isOnline = isOnline,
                    ),
                    lang,
                    prefs.enabled,
                )
            }.distinctUntilChanged()
                .collect { (status, lang, enabled) ->
                    if (enabled) {
                        StatusNotifier.notify(context, status, lang)
                    } else {
                        StatusNotifier.clear(context)
                    }
                }
        }
    }

    private fun relativeLabel(
        epochMs: Long,
        lang: DisplayLanguage = DisplayLanguage.EN,
    ): String = QuakeFormat.relativeTime(Instant.ofEpochMilli(epochMs), Instant.now(), locale = lang.locale())

    /** Persists onboarding completion, flipping the entry point to MainScreen. */
    fun completeOnboarding() {
        repository.completeOnboarding()
    }
}

/** The persisted half of [ProtectionStatus], collected as one value. */
private data class StatusPreferences(
    val enabled: Boolean,
    val alertsEnabled: Boolean,
    val autoSyncEnabled: Boolean,
    val lastSyncAtMs: Long?,
    val languageTag: String? = null,
)

/** The OS-owned half of [ProtectionStatus], polled rather than observed. */
private data class SystemState(
    val notificationsPermitted: Boolean,
    val batteryUnrestricted: Boolean,
    val fullscreenIntentGranted: Boolean,
    val locationPermitted: Boolean,
)

private data class StartupPreferences(
    val onboardingCompleted: Boolean,
    val displayLang: DisplayLanguage,
    val alertsEnabled: Boolean,
)

private data class UpdateSnapshot(
    val hydrated: Boolean,
    val bannerUpdate: AppUpdateInfo?,
)
