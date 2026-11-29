// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.settings

import androidx.compose.runtime.Immutable
import id.web.quakealert.BuildConfig
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.domain.AppUpdateInfo
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.resolveDisplayLanguage
import java.util.Locale

/**
 * Selectable app languages shown in the "Language" segmented control (Figma node
 * 1:912). Mirrors the "System / EN / ID" pills (D-022).
 *
 * @param tag the BCP-47 tag persisted by [AppSettingsRepository.setLanguage], kept
 *   separate from [label] so the stored value stays a language tag rather than a
 *   piece of UI text. Null means System (no stored choice): the display language
 *   follows the device locale. The SYSTEM label is fixed English like "EN"/"ID".
 */
enum class AppLanguage(val label: String, val tag: String?) {
    SYSTEM("System", null),
    EN("EN", "en"),
    ID("ID", "id");

    companion object {
        /**
         * The entry for [tag]: null means System, unknown tags fall back to [EN]
         * (D-022; pre-release installs that stored "en" stay explicit English).
         */
        fun fromTag(tag: String?): AppLanguage =
            if (tag == null) SYSTEM
            else entries.firstOrNull { it.tag.equals(tag, ignoreCase = true) } ?: EN
    }

    /** Render-language twin of this preference (see [DisplayLanguage]). */
    fun toDisplay(system: Locale = Locale.getDefault()): DisplayLanguage =
        resolveDisplayLanguage(tag, system)
}

/**
 * Immutable UI state for the Settings screen (Figma node 1:845). Hoisted into
 * [SettingsViewModel] and consumed by the stateless [SettingsScreen] following
 * unidirectional data flow.
 *
 * Everything here except the transient flags is persisted: the toggles, the unit
 * system and the language come from [AppSettingsRepository], and the identity
 * fields from [id.web.quakealert.data.local.SessionStore].
 *
 * The alert radius is deliberately absent — it is fixed by
 * [id.web.quakealert.domain.SafetyPolicy] and no longer a piece of state the user
 * can change, so it is read straight from the policy where it needs displaying.
 *
 * @param locationLabel the reverse-geocoded name of the last synced position, or
 *   null when the device has never synced one.
 * @param latitude latitude of the last synced position, centring the coverage
 *   card's basemap, or null when none was ever synced — a map confidently centred
 *   on somewhere the user is not is worse than one that admits it has no fix, and
 *   [locationPillLabel] already says so.
 * @param longitude longitude of the last synced position; see [latitude].
 * @param lastSyncLabel human-readable last-sync time ("2 min. ago"), or null for
 *   "never".
 * @param autoSyncLocation whether the app refreshes the position on its own at
 *   start-up when the stored one has gone stale.
 * @param notificationsEnabled the user's own alert switch. Independent of the OS
 *   `POST_NOTIFICATIONS` grant, which [notificationPermissionGranted] carries — a
 *   revoked system permission has to be surfaced rather than silently flipping the
 *   user's preference.
 * @param notificationPermissionGranted whether the OS currently allows posting.
 * @param locationPermissionGranted whether the OS currently allows reading a
 *   position. Without it the device never registers a location, so every alert is
 *   filtered out by distance before it can be shown — which looks exactly like a
 *   quiet week.
 * @param batteryUnrestricted whether the app is exempt from battery optimisation.
 *   Doze can delay a data-only push, so this is a delivery setting, not a nicety.
 * @param inUseAlertWarning diagnostic warning about degraded in-use (unlocked)
 *   alert presentation (D-017, U-012), or null when healthy — in which case no
 *   warning is rendered at all. Re-read with the other system state on every
 *   resume; never persisted, never consulted by alert handling.
 * @param isSyncing a position sync is in flight (the refresh control spins).
 * @param statusMessage one-line result of the last action, shown as a pill and
 *   cleared by the next one.
 * @param pseudonym display name of the anonymous identity, null before bootstrap.
 * @param userId the server-side id of that identity, for support requests.
 * @param isRerolling a pseudonym reroll is in flight.
 * @param isResetting a profile reset (new identity) is in flight.
 * @param showResetDialog whether the destructive-reset confirmation is open.
 * @param pendingNotificationsDisable whether the turn-off-warnings confirmation is
 *   open. Transient UI state only — the setting itself persists through
 *   [AppSettingsRepository.setNotificationsEnabled] when the dialog is confirmed.
 * @param lightMode "Light Mode (Beta)" toggle — inert and badged "Coming Soon"
 *   while the app stays dark-theme only.
 * @param language selected app language, applied to user copy throughout the
 *   app (see [DisplayLanguage]). Fresh installs resolve the system locale first;
 *   this preference wins once chosen.
 * @param unitSystem distance unit system, shared with History and Sensors.
 * @param appCredit primary credit line on the About card.
 * @param appVersion secondary version line on the About card.
 * @param showAboutModal whether the About overlay ([AboutModalDialog]) is open.
 */
@Immutable
data class SettingsUiState(
    val locationLabel: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val lastSyncLabel: String? = null,
    val autoSyncLocation: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val statusNotification: Boolean = false,
    val notificationPermissionGranted: Boolean = true,
    val locationPermissionGranted: Boolean = true,
    val batteryUnrestricted: Boolean = false,
    val fullscreenIntentGranted: Boolean = true,
    val inUseAlertWarning: String? = null,
    val isSyncing: Boolean = false,
    val statusMessage: String? = null,
    val pseudonym: String? = null,
    val userId: String? = null,
    val isRerolling: Boolean = false,
    val isResetting: Boolean = false,
    val showResetDialog: Boolean = false,
    val pendingNotificationsDisable: Boolean = false,
    val lightMode: Boolean = false,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val unitSystem: UnitSystem = UnitSystem.METRIC,
    val appCredit: String = "QuakeAlert App by @banana-pixel",
    val appVersion: String = "v ${BuildConfig.VERSION_NAME}",
    val showAboutModal: Boolean = false,
    val availableUpdate: AppUpdateInfo? = null,
    val isCheckingUpdate: Boolean = false
) {

    /** Map-card header text; falls back to a prompt when no position is stored. */
    fun locationPillLabel(lang: DisplayLanguage = DisplayLanguage.EN): String =
        locationLabel?.takeIf { it.isNotBlank() }
            ?: if (lang == DisplayLanguage.ID) locationNotSetId() else "Location not set"

    // Indonesian branch (B2).
    private fun locationNotSetId(): String = "Lokasi belum diatur"

    /** Pre-formatted "Last Sync : {time}" info-pill text. */
    fun lastSyncPillLabel(lang: DisplayLanguage = DisplayLanguage.EN): String {
        val never = if (lang == DisplayLanguage.ID) neverId() else "never"
        val prefix = if (lang == DisplayLanguage.ID) lastSyncPrefixId() else "Last Sync : "
        return "$prefix${lastSyncLabel ?: never}"
    }

    // Indonesian branches (B2).
    private fun neverId(): String = "belum pernah"
    private fun lastSyncPrefixId(): String = "Sinkron Terakhir : "

    /**
     * Radius of the map preview's geofence circle as a fraction of the card's
     * shorter side.
     *
     * A constant now that the radius is: the circle used to grow with the slider,
     * and with the slider gone a fixed, generous fraction is the honest drawing —
     * the coverage it represents no longer varies.
     */
    val geofenceFraction: Float get() = FIXED_GEOFENCE_FRACTION

    /**
     * Whether alerts can actually reach the user right now: their own switch is on
     * *and* the OS still permits notifications.
     */
    val alertsDeliverable: Boolean
        get() = notificationsEnabled && notificationPermissionGranted

    /**
     * How many of the four delivery prerequisites are satisfied, for the hub's
     * "3 of 4 ready" summary.
     *
     * Counted rather than reduced to a boolean because partial readiness is the
     * common case and the honest thing to print: an app with notifications but no
     * location will pass any single check the user happens to look at.
     */
    val permissionsReadyCount: Int
        get() = listOf(
            notificationPermissionGranted,
            locationPermissionGranted,
            batteryUnrestricted,
            fullscreenIntentGranted
        ).count { it }

    /** Total prerequisites the hub lists. */
    val permissionsTotal: Int get() = PERMISSIONS_TOTAL

    /** Whether every prerequisite is satisfied — the hub's only all-clear. */
    val allPermissionsReady: Boolean get() = permissionsReadyCount == PERMISSIONS_TOTAL

    private companion object {
        const val PERMISSIONS_TOTAL = 4
        const val FIXED_GEOFENCE_FRACTION = 0.8f
    }
}
