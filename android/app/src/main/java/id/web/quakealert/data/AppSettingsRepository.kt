// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import id.web.quakealert.data.network.AppUpdateStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The preferences DataStore file, declared as a top-level extension property so
 * all [AppSettingsRepository] instances share one store — the five ViewModels that
 * construct the repository directly would otherwise open five DataStores over the
 * same file, which throws at runtime.
 *
 * [SharedPreferencesMigration] carries over the two keys the SharedPreferences
 * implementation used (`onboarding_completed`, `unit_system`) under their original
 * names, so an upgrading install does not get shown onboarding again.
 */
private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "quakealert_app_settings",
    produceMigrations = { context ->
        listOf(SharedPreferencesMigration(context, "quakealert_app_settings"))
    },
)

/**
 * App-level preferences: onboarding state, units, and the flags behind the
 * Settings screen.
 *
 * The alert radius is deliberately absent: it is a safety decision the system
 * makes, not a preference (see [id.web.quakealert.domain.SafetyPolicy]).
 *
 * Backed by Jetpack DataStore as .clinerules/20 rule 7 requires. The reactive
 * [Flow] API predates the migration and is unchanged, so call sites did not move;
 * the mutators stayed non-suspend for the same reason and dispatch their writes
 * onto [scope], a process-lifetime scope. A write that outlives its ViewModel is
 * the desired behaviour here — the value must land even if the screen goes away.
 *
 * Separate from [id.web.quakealert.data.local.SessionStore] on purpose: this is
 * disposable UI state, that one is identity.
 */
class AppSettingsRepository(
    context: Context,
    private val scope: CoroutineScope = sharedScope,
) : AppUpdateStorage {
    private val dataStore = context.applicationContext.settingsDataStore

    /**
     * Emits whether the user has finished onboarding. Defaults to `false` on a
     * fresh install so onboarding is the entry point.
     */
    val isOnboardingCompleted: Flow<Boolean> =
        read { it[KEY_ONBOARDING_COMPLETED] ?: false }

    /** Marks onboarding as finished so the app opens straight into MainScreen. */
    fun completeOnboarding() = write { it[KEY_ONBOARDING_COMPLETED] = true }

    /** Emits the selected distance unit system, [UnitSystem.METRIC] by default. */
    val unitSystem: Flow<UnitSystem> =
        read { prefs ->
            prefs[KEY_UNIT_SYSTEM]
                ?.let { stored -> runCatching { UnitSystem.valueOf(stored) }.getOrNull() }
                ?: UnitSystem.METRIC
        }

    /** Persists the distance unit system for the History / Sensors / Settings screens. */
    fun setUnitSystem(unit: UnitSystem) = write { it[KEY_UNIT_SYSTEM] = unit.name }

    /** Whether the app refreshes the stored position on start. On by default. */
    val autoSyncLocation: Flow<Boolean> = read { it[KEY_AUTO_SYNC_LOCATION] ?: true }

    fun setAutoSyncLocation(enabled: Boolean) = write { it[KEY_AUTO_SYNC_LOCATION] = enabled }

    /**
     * The user's own alert toggle, distinct from the `POST_NOTIFICATIONS` grant:
     * the OS permission says the app *may* post, this says the user *wants* it.
     */
    val notificationsEnabled: Flow<Boolean> = read { it[KEY_NOTIFICATIONS_ENABLED] ?: true }

    fun setNotificationsEnabled(enabled: Boolean) = write {
        it[KEY_NOTIFICATIONS_ENABLED] = enabled
    }

    /**
     * Epoch milliseconds of the last accepted `PUT /users/location`, or null when
     * the position has never been synced. Null is what the Settings row renders as
     * "Never", so it is deliberately not `0`.
     */
    val lastSyncAtMs: Flow<Long?> = read { it[KEY_LAST_SYNC_AT_MS] }

    fun setLastSyncAtMs(epochMs: Long) = write { it[KEY_LAST_SYNC_AT_MS] = epochMs }

    /**
     * The regional chat channel the server says applies to the last synced position,
     * or null when it has none.
     *
     * Stored here, and not derived on the Chat screen, because the fact is produced by
     * `PUT /users/location` and consumed somewhere else entirely: it is what tells Chat
     * that a room the user could not see a moment ago now exists. DataStore because it
     * has to survive process death — otherwise a cold start would look like a change and
     * reconnect the socket for nothing.
     */
    val regionCode: Flow<String?> = read { it[KEY_REGION_CODE] }

    /** Records the region the server derived; blank and null both mean "global only". */
    fun setRegionCode(code: String?) = write {
        val trimmed = code?.trim().orEmpty()
        if (trimmed.isEmpty()) it.remove(KEY_REGION_CODE) else it[KEY_REGION_CODE] = trimmed
    }

    /**
     * Whether the ongoing readiness status notification is shown in the shade.
     *
     * Default **true**: keeps delivery gaps (missing permissions or disabled alerts)
     * visible in the shade; users can still toggle it off in Settings. See
     * [id.web.quakealert.service.StatusNotifier].
     */
    val statusNotification: Flow<Boolean> = read { it[KEY_STATUS_NOTIFICATION] ?: true }

    fun setStatusNotification(enabled: Boolean) = write {
        it[KEY_STATUS_NOTIFICATION] = enabled
    }

    /**
     * The last alert this device actually *showed* — its one-line summary and when it
     * was posted — or null when none ever has been.
     *
     * Written by [id.web.quakealert.service.WarningNotifier] at the moment a warning
     * reaches the shade, not when one arrives on the socket: the status notification
     * uses it to answer "has this thing ever done anything?", and an alert the user was
     * never shown is not an answer to that.
     *
     * The two keys are exposed as one flow so the pair can never be read half-updated.
     */
    val lastAlert: Flow<LastAlert?> =
        read { prefs ->
            val at = prefs[KEY_LAST_ALERT_AT_MS]
            val summary = prefs[KEY_LAST_ALERT_SUMMARY]
            if (at == null || summary.isNullOrBlank()) null else LastAlert(at, summary)
        }

    /** Records a shown alert, replacing any earlier one. Only the latest is kept. */
    fun setLastAlert(
        summary: String,
        epochMs: Long,
    ) = write {
        it[KEY_LAST_ALERT_AT_MS] = epochMs
        it[KEY_LAST_ALERT_SUMMARY] = summary
    }

    /**
     * Event id of the most recent local drill test, or null when none has run.
     *
     * A new test clears this id first, so a previous test's notification can
     * never accumulate in the shade: without a server `EVENT_RESOLVED` coming
     * for synthetic ids, the next test is the only reliable sweeper.
     */
    val lastLocalTestEventId: Flow<String?> = read { it[KEY_LAST_LOCAL_TEST_EVENT_ID] }

    fun setLastLocalTestEventId(eventId: String?) = write {
        if (eventId.isNullOrBlank()) {
            it.remove(KEY_LAST_LOCAL_TEST_EVENT_ID)
        } else {
            it[KEY_LAST_LOCAL_TEST_EVENT_ID] = eventId
        }
    }

    /**
     * UI language tag, or null for System (D-022).
     *
     * Null means no explicit choice:
     * [id.web.quakealert.domain.resolveDisplayLanguage] follows
     * `Locale.getDefault()` (Indonesian → ID, anything else → EN). An explicit
     * user choice wins and is mirrored to the system per-app language page via
     * framework `LocaleManager` on API 33+ (see `SettingsViewModel`).
     * Installs that already stored `"en"` count as explicit English
     * (pre-release, accepted) — no migration rewrites them to null.
     */
    val language: Flow<String?> = read { it[KEY_LANGUAGE] }

    /** Persists an explicit choice, or clears it back to System when null (D-022). */
    fun setLanguage(tag: String?) = write {
        if (tag == null) it.remove(KEY_LANGUAGE) else it[KEY_LANGUAGE] = tag
    }

    /** One-shot read of the auto-sync flag. */
    suspend fun readAutoSyncLocation(): Boolean = autoSyncLocation.first()

    /** One-shot read of the last position sync, null when never synced. */
    suspend fun readLastSyncAtMs(): Long? = lastSyncAtMs.first()

    /** Epoch ms of the most recent successful app-version check. */
    val lastAppUpdateCheckMs: Flow<Long?> = read { it[KEY_LAST_APP_UPDATE_CHECK_MS] }

    override suspend fun readLastAppUpdateCheckMs(): Long? = lastAppUpdateCheckMs.first()

    override fun setLastAppUpdateCheckMs(epochMs: Long) = write {
        it[KEY_LAST_APP_UPDATE_CHECK_MS] = epochMs
    }

    /** Cached JSON payload from `GET /api/v1/app/version` for cold-start display. */
    val cachedAppVersionJson: Flow<String?> = read { it[KEY_CACHED_APP_VERSION_JSON] }

    override suspend fun readCachedAppVersionJson(): String? = cachedAppVersionJson.first()

    override fun setCachedAppVersionJson(payload: String?) = write {
        if (payload.isNullOrBlank()) {
            it.remove(KEY_CACHED_APP_VERSION_JSON)
        } else {
            it[KEY_CACHED_APP_VERSION_JSON] = payload
        }
    }

    /** Latest `versionCode` whose MainScreen optional update banner was dismissed by the user. */
    override val dismissedUpdateVersionCode: Flow<Int?> = read { it[KEY_DISMISSED_UPDATE_VERSION_CODE] }

    /** Epoch ms when the user last dismissed the optional update banner (24h snooze). */
    override val dismissedUpdateAtMs: Flow<Long?> = read { it[KEY_DISMISSED_UPDATE_AT_MS] }

    override fun setDismissedUpdateVersionCode(versionCode: Int) = write {
        it[KEY_DISMISSED_UPDATE_VERSION_CODE] = versionCode
    }

    override fun setDismissedUpdateAtMs(epochMs: Long) = write {
        it[KEY_DISMISSED_UPDATE_AT_MS] = epochMs
    }

    private fun <T> read(transform: (Preferences) -> T): Flow<T> = dataStore.data.map(transform).distinctUntilChanged()

    private fun write(mutate: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        scope.launch {
            runCatching { dataStore.edit(mutate) }
                .onFailure { Log.w(TAG, "Failed to persist app settings", it) }
        }
    }

    companion object {
        private const val TAG = "AppSettingsRepo"
        private val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_UNIT_SYSTEM = stringPreferencesKey("unit_system")
        private val KEY_AUTO_SYNC_LOCATION = booleanPreferencesKey("auto_sync_location")
        private val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        private val KEY_LAST_SYNC_AT_MS = longPreferencesKey("last_sync_at_ms")
        private val KEY_LANGUAGE = stringPreferencesKey("language")
        private val KEY_REGION_CODE = stringPreferencesKey("region_code")
        private val KEY_STATUS_NOTIFICATION = booleanPreferencesKey("status_notification")
        private val KEY_LAST_ALERT_AT_MS = longPreferencesKey("last_alert_at_ms")
        private val KEY_LAST_ALERT_SUMMARY = stringPreferencesKey("last_alert_summary")
        private val KEY_LAST_LOCAL_TEST_EVENT_ID = stringPreferencesKey("last_local_test_event_id")
        private val KEY_LAST_APP_UPDATE_CHECK_MS = longPreferencesKey("last_app_update_check_ms")
        private val KEY_CACHED_APP_VERSION_JSON = stringPreferencesKey("cached_app_version_json")
        private val KEY_DISMISSED_UPDATE_VERSION_CODE = intPreferencesKey("dismissed_update_version_code")
        private val KEY_DISMISSED_UPDATE_AT_MS = longPreferencesKey("dismissed_update_at_ms")
    }
}

/**
 * The last alert shown on this device: [summary] is display copy already ("Intensity IV
 * near Cianjur"), [atMs] the epoch millisecond it was posted.
 *
 * A pair rather than two flows because the status line reads both or neither.
 */
data class LastAlert(
    val atMs: Long,
    val summary: String,
)
