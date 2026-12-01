// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.settings

import android.app.Application
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.data.network.ApiException
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.UpdateCheckOutcome
import id.web.quakealert.data.network.mapper.QuakeFormat
import id.web.quakealert.data.users.LocationSyncResult
import id.web.quakealert.device.alertPresentationHealth
import id.web.quakealert.device.canPostNotifications
import id.web.quakealert.device.canUseFullScreenIntentCompat
import id.web.quakealert.device.hasLocationPermission
import id.web.quakealert.device.isBatteryUnrestricted
import id.web.quakealert.device.warningCopy
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.SafetyPolicy
import id.web.quakealert.service.AlertRaiser
import id.web.quakealert.ui.common.errorCopy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * Hosts the [SettingsUiState] and turns every control on the Settings screen into
 * a real effect.
 *
 * Two collaborators, no DI: [AppSettingsRepository] for the persisted preferences
 * and [QuakeNetwork] for the identity, the position sync and the sensor count.
 * Each persisted flow is collected into one [MutableStateFlow] rather than folded
 * through `combine`, because the screen also carries transient state (an in-flight
 * sync, the last status line) that no repository owns — one writable state holder
 * keeps both kinds in a single emission and avoids a seven-way combine.
 *
 * There is no radius control any more: the alert radius is fixed by
 * [id.web.quakealert.domain.SafetyPolicy] and identical on the server, so the only
 * thing this screen still syncs is the position — which is what makes the station
 * count and the targeting work at all.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = AppSettingsRepository(application)
    private val network = QuakeNetwork.from(application)

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        observePreferences()
        observeIdentity()
        observeAppUpdate()
        refreshSystemState()
    }

    private fun observeAppUpdate() {
        viewModelScope.launch {
            network.appUpdateChecker.state.collect { updateState ->
                _uiState.update {
                    it.copy(
                        availableUpdate = updateState.availableUpdate,
                        isCheckingUpdate = updateState.isChecking
                    )
                }
            }
        }
    }

    /** Mirrors the persisted preferences into state as they change. */
    private fun observePreferences() {
        viewModelScope.launch {
            repository.unitSystem.collect { unit -> _uiState.update { it.copy(unitSystem = unit) } }
        }
        viewModelScope.launch {
            repository.autoSyncLocation.collect { on -> _uiState.update { it.copy(autoSyncLocation = on) } }
        }
        viewModelScope.launch {
            repository.notificationsEnabled.collect { on ->
                _uiState.update { it.copy(notificationsEnabled = on) }
            }
        }
        viewModelScope.launch {
            repository.statusNotification.collect { on ->
                _uiState.update { it.copy(statusNotification = on) }
            }
        }
        viewModelScope.launch {
            // Formatted on arrival: the pill reads "2 minutes ago", and the epoch
            // value it comes from means nothing to the screen.
            repository.lastSyncAtMs.collect { at ->
                _uiState.update {
                    it.copy(lastSyncLabel = at?.toRelativeLabel(it.language.toDisplay()))
                }
            }
        }
        viewModelScope.launch {
            repository.language.collect { tag ->
                val lang = AppLanguage.fromTag(tag)
                // Re-rendered, not just relabelled: the "last sync" pill bakes
                // the relative age ("2 minutes ago") at format time, so a
                // language switch must recompute it from the stored epoch.
                val at = runCatching { repository.lastSyncAtMs.first() }.getOrNull()
                _uiState.update {
                    it.copy(
                        language = lang,
                        lastSyncLabel = at?.toRelativeLabel(lang.toDisplay())
                    )
                }
            }
        }
    }

    /** Mirrors the anonymous identity and the last synced position into state. */
    private fun observeIdentity() {
        viewModelScope.launch {
            network.sessionStore.session.collect { session ->
                _uiState.update {
                    it.copy(pseudonym = session?.pseudonym, userId = session?.userId)
                }
            }
        }
        viewModelScope.launch {
            network.sessionStore.userLocation.collect { location ->
                _uiState.update {
                    it.copy(
                        locationLabel = location?.locationName,
                        latitude = location?.latitude,
                        longitude = location?.longitude
                    )
                }
            }
        }
    }

    /**
     * Re-reads the two pieces of state the user can change outside the app — the
     * notification grant, the location grant and the battery-optimisation exemption.
     *
     * Called from `init` and again whenever the screen resumes, since both can be
     * revoked in system Settings while the app sits in the background.
     */
    fun refreshSystemState() {
        val context = getApplication<Application>()
        val presentationHealth = context.alertPresentationHealth()
        if (presentationHealth.isNotEmpty()) {
            Log.w(TAG, "in-use alert presentation degraded: $presentationHealth")
        }
        _uiState.update {
            it.copy(
                notificationPermissionGranted = context.canPostNotifications(),
                locationPermissionGranted = context.hasLocationPermission(),
                batteryUnrestricted = context.isBatteryUnrestricted(),
                fullscreenIntentGranted = context.canUseFullScreenIntentCompat(),
                inUseAlertWarning = presentationHealth.warningCopy(it.language.toDisplay())
            )
        }
    }

    /** Toggles the "Auto Sync Location" switch. */
    fun onAutoSyncToggled(enabled: Boolean) {
        repository.setAutoSyncLocation(enabled)
        _uiState.update { it.copy(autoSyncLocation = enabled) }
    }

    /**
     * Toggles the user's own alert switch.
     *
     * Turning it ON is immediate — re-enabling protection should never need a
     * confirmation. Turning it OFF opens the confirm dialog instead of persisting:
     * the switch flips visually only after [onNotificationsDisableConfirmed]. The
     * pending flag is transient state; until confirmed, nothing has changed.
     *
     * Turning it on without the OS grant is reported rather than silently stored as
     * "on": the switch would then claim alerts are enabled while the system drops
     * every notification.
     */
    fun onNotificationsToggled(enabled: Boolean) {
        if (enabled) {
            setNotificationsEnabled(true)
            if (!getApplication<Application>().canPostNotifications()) {
                post("Allow notifications in system settings for alerts to arrive")
            }
        } else {
            _uiState.update { it.copy(pendingNotificationsDisable = true) }
        }
    }

    /**
     * "Cancel" on the turn-off dialog: discard the request, leave the setting alone.
     */
    fun onNotificationsDisableCancelled() {
        _uiState.update { it.copy(pendingNotificationsDisable = false) }
    }

    /**
     * "Turn off" on the dialog: now, and only now, does the setting persist off.
     */
    fun onNotificationsDisableConfirmed() {
        _uiState.update { it.copy(pendingNotificationsDisable = false) }
        setNotificationsEnabled(false)
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        repository.setNotificationsEnabled(enabled)
        _uiState.update { it.copy(notificationsEnabled = enabled) }
    }

    /**
     * "Uji Peringatan Gempa" — runs a synthetic drill through the same raise
     * pipeline a server drill travels (validity, dedup, gate, emergency
     * notification, full-screen activity, D-019 logging). Only the event
     * source differs. The drill itself is the feedback, so a run posts
     * nothing; refusals are reported instead — a button that does nothing
     * visible is indistinguishable from a broken alert pipeline.
     */
    fun onTestNotification() {
        val lang = _uiState.value.language.toDisplay()
        viewModelScope.launch {
            when (AlertRaiser.runLocalTest(getApplication())) {
                AlertRaiser.LocalTestOutcome.RAN -> Unit
                AlertRaiser.LocalTestOutcome.SWITCH_OFF -> post(
                    if (lang == DisplayLanguage.ID) {
                        "Nyalakan peringatan gempa dulu untuk menjalankan uji latihan."
                    } else {
                        "Turn on earthquake alerts first to run the drill test."
                    }
                )
                AlertRaiser.LocalTestOutcome.NO_PERMISSION -> post(
                    if (lang == DisplayLanguage.ID) {
                        "Izinkan notifikasi di pengaturan sistem untuk menguji peringatan"
                    } else {
                        "Allow notifications in system settings to test alerts"
                    }
                )
            }
        }
    }

    /**
     * Toggles the quiet ongoing status notification.
     *
     * Turning it on without the OS grant is reported, for the same reason the alert
     * switch does: the notification cannot post, so the switch would otherwise be the
     * only evidence of a feature the user can never see.
     */
    fun onStatusNotificationToggled(enabled: Boolean) {
        repository.setStatusNotification(enabled)
        _uiState.update { it.copy(statusNotification = enabled) }
        if (enabled && !getApplication<Application>().canPostNotifications()) {
            post("Allow notifications in system settings to show the status")
        }
    }

    /**
     * "Sync Location Now" — acquires a fix and pushes it, bypassing the
     * moved-less-than-1-km shortcut so an explicit tap always produces a result.
     */
    fun onSyncLocationNow() {
        if (_uiState.value.isSyncing) return
        _uiState.update { it.copy(isSyncing = true, statusMessage = null) }
        viewModelScope.launch {
            val result = network.userLocationRepository.sync(force = true)
            _uiState.update {
                it.copy(isSyncing = false, statusMessage = result.toMessage(it.language.toDisplay()))
            }
        }
    }

    /**
     * The user declined the location prompt raised by "Sync Now".
     *
     * Points at system Settings rather than re-asking: after a decline the OS stops
     * showing the dialog, so a second tap on the button would do nothing visible.
     */
    fun onLocationPermissionDenied() {
        post("Location permission denied. Enable it in system Settings to sync.")
    }

    /**
     * Toggles "Light Mode (Beta)".
     *
     * Rendered disabled and badged "Coming Soon" — the app ships dark-theme only —
     * so this never fires from the UI. Kept wired so enabling the control is a
     * one-flag change once a light palette exists.
     */
    fun onLightModeToggled(enabled: Boolean) {
        _uiState.update { it.copy(lightMode = enabled) }
    }

    /**
     * Selects the app language. Persisted so the choice survives a restart, and
     * applied to user copy throughout the app (see [DisplayLanguage]).
     *
     * Null (System) clears the stored tag so the device locale decides (D-022);
     * an explicit choice is additionally mirrored to the system per-app language
     * page via framework `LocaleManager` on API 33+ (version-guarded, in-app
     * only below 33, no new dependency). A mirror failure only logs: the
     * in-app resolution is the authority.
     */
    fun onLanguageSelected(language: AppLanguage) {
        repository.setLanguage(language.tag)
        _uiState.update { it.copy(language = language) }
        mirrorToSystemLocales(language.tag)
        network.pushRegistrar.syncLanguage(language.toDisplay())
    }

    private fun mirrorToSystemLocales(tag: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            val context = getApplication<Application>()
            val localeManager = context.getSystemService(LocaleManager::class.java) ?: return
            val locales = if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
            localeManager.setApplicationLocales(locales)
        } catch (e: Exception) {
            Log.w(TAG, "mirror app locales failed", e)
        }
    }

    /** Selects the distance unit system, shared with History and Sensors. */
    fun onUnitSelected(unit: UnitSystem) {
        repository.setUnitSystem(unit)
        _uiState.update { it.copy(unitSystem = unit) }
    }

    /** Asks the server for a new pseudonym; a 429 is the once-per-60s cooldown. */
    fun onRerollPseudonym() {
        if (_uiState.value.isRerolling) return
        _uiState.update { it.copy(isRerolling = true, statusMessage = null) }
        viewModelScope.launch {
            val lang = _uiState.value.language.toDisplay()
            val message = network.apiClient.rerollPseudonym().fold(
                onSuccess = { pseudonym ->
                    if (lang == DisplayLanguage.ID) {
                        "Nama samaran Anda sekarang $pseudonym"
                    } else {
                        "You are now $pseudonym"
                    }
                },
                onFailure = { error ->
                    if ((error as? ApiException)?.httpCode == HTTP_TOO_MANY_REQUESTS) {
                        if (lang == DisplayLanguage.ID) {
                            "Nama samaran hanya bisa diganti sekali per menit. Coba lagi sebentar lagi."
                        } else {
                            "You can change your pseudonym once a minute. Try again shortly."
                        }
                    } else {
                        val action = if (lang == DisplayLanguage.ID) {
                            "Tidak bisa mengganti nama samaran"
                        } else {
                            "Could not change your pseudonym"
                        }
                        failureMessage(action, error, lang)
                    }
                }
            )
            _uiState.update { it.copy(isRerolling = false, statusMessage = message) }
        }
    }

    /** Opens the reset confirmation. Destructive: the old identity is unrecoverable. */
    fun onResetProfileRequested() {
        _uiState.update { it.copy(showResetDialog = true) }
    }

    /** Dismisses the reset confirmation without touching the identity. */
    fun onResetProfileDismissed() {
        _uiState.update { it.copy(showResetDialog = false) }
    }

    /**
     * Discards the anonymous identity and bootstraps a fresh one.
     *
     * There is no refresh endpoint: `POST /auth/anonymous` mints a *new* `user_id`
     * and pseudonym, so the server knows nothing about this device afterwards. The
     * position and the FCM token are therefore re-pushed against the new identity —
     * skipping that would leave the server with no position to target and no push
     * registration, i.e. no alerts.
     */
    fun onResetProfileConfirmed() {
        if (_uiState.value.isResetting) return
        _uiState.update { it.copy(showResetDialog = false, isResetting = true, statusMessage = null) }
        viewModelScope.launch {
            val lang = _uiState.value.language.toDisplay()
            val message = runCatching {
                network.authRepository.invalidate()
                network.authRepository.ensureToken()
                network.userLocationRepository.sync(force = true)
                network.pushRegistrar.register()
            }.fold(
                onSuccess = {
                    if (lang == DisplayLanguage.ID) {
                        "Profil anonim baru berhasil dibuat"
                    } else {
                        "New anonymous profile created"
                    }
                },
                onFailure = { error ->
                    Log.w(TAG, "profile reset failed", error)
                    val action = if (lang == DisplayLanguage.ID) {
                        "Tidak bisa membuat profil baru"
                    } else {
                        "Could not create a new profile"
                    }
                    failureMessage(action, error, lang)
                }
            )
            _uiState.update { it.copy(isResetting = false, statusMessage = message) }
        }
    }

    /**
     * Floating-message copy for a failed action: what the user asked for, then why it
     * did not happen, from the shared [errorCopy] classification.
     *
     * Two short clauses rather than the mapper's full card copy, because this is a
     * message floating over a screen the user is still using. What it replaces was
     * never copy at all: `error.message` is the server's operator text, in
     * Indonesian, or a socket state from OkHttp.
     */
    private fun failureMessage(
        action: String,
        error: Throwable,
        lang: DisplayLanguage = DisplayLanguage.EN
    ): String =
        "$action: ${errorCopy(error, lang = lang).title.replaceFirstChar { it.lowercase() }}"

    /** Clears the status pill once the user has had a chance to read it. */
    fun onStatusMessageShown() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    /** Opens the About overlay from the "More About Us" call-to-action. */
    fun onMoreAboutUs() {
        _uiState.update { it.copy(showAboutModal = true) }
    }

    /** Closes the About overlay — close button, back press or outside tap. */
    fun onAboutDismissed() {
        _uiState.update { it.copy(showAboutModal = false) }
    }

    /** Manually checks GET /api/v1/app/version from the Settings About card. */
    fun onCheckForUpdates() {
        if (_uiState.value.isCheckingUpdate) return
        viewModelScope.launch {
            val outcome = network.appUpdateChecker.checkNow()
            val lang = _uiState.value.language.toDisplay()
            when (outcome) {
                UpdateCheckOutcome.UP_TO_DATE -> post(
                    if (lang == DisplayLanguage.ID) "Aplikasi sudah versi terbaru"
                    else "You are on the latest version"
                )
                UpdateCheckOutcome.FAILED -> post(
                    if (lang == DisplayLanguage.ID) "Gagal memeriksa pembaruan"
                    else "Could not check for updates"
                )
                UpdateCheckOutcome.UPDATE_AVAILABLE -> Unit
            }
        }
    }

    private fun post(message: String) {
        _uiState.update { it.copy(statusMessage = message) }
    }

    private fun Long.toRelativeLabel(lang: DisplayLanguage = DisplayLanguage.EN): String =
        QuakeFormat.relativeTime(Instant.ofEpochMilli(this), Instant.now(), lang.locale())

    private fun LocationSyncResult.toMessage(lang: DisplayLanguage = DisplayLanguage.EN): String = when (this) {
        is LocationSyncResult.Updated -> if (lang == DisplayLanguage.ID) toMessageIdUpdated() else "Location updated"
        is LocationSyncResult.Unchanged -> if (lang == DisplayLanguage.ID) {
            toMessageIdUnchanged()
        } else {
            "Location unchanged. You have not moved."
        }
        LocationSyncResult.PermissionDenied -> if (lang == DisplayLanguage.ID) {
            toMessageIdPermission()
        } else {
            "Location permission is needed to sync"
        }
        LocationSyncResult.NoFix -> if (lang == DisplayLanguage.ID) {
            toMessageIdNoFix()
        } else {
            "Could not get a location fix. Try again outdoors."
        }
        is LocationSyncResult.Failed -> failureMessage("Could not update your location", cause, lang)
    }

    // Indonesian branches (B2).
    private fun toMessageIdUpdated(): String = "Lokasi diperbarui"
    private fun toMessageIdUnchanged(): String = "Lokasi tidak berubah. Anda belum berpindah."
    private fun toMessageIdPermission(): String = "Izin lokasi diperlukan untuk sinkronisasi"
    private fun toMessageIdNoFix(): String = "Tidak mendapatkan lokasi. Coba lagi di luar ruangan."

    private companion object {
        const val TAG = "SettingsViewModel"
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
