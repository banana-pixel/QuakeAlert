// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.network

import id.web.quakealert.BuildConfig
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.network.model.AppVersionDto
import id.web.quakealert.domain.AppUpdateInfo
import id.web.quakealert.domain.evaluateAppUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class UpdateCheckOutcome {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    FAILED,
}

data class AppUpdateState(
    val availableUpdate: AppUpdateInfo? = null,
    val isChecking: Boolean = false,
    val lastOutcome: UpdateCheckOutcome? = null,
)

/** Narrow persistence port for [AppUpdateChecker] so JVM unit tests need no Android Context. */
interface AppUpdateStorage {
    val dismissedUpdateVersionCode: Flow<Int?>
    val dismissedUpdateAtMs: Flow<Long?>

    suspend fun readLastAppUpdateCheckMs(): Long?

    fun setLastAppUpdateCheckMs(epochMs: Long)

    suspend fun readCachedAppVersionJson(): String?

    fun setCachedAppVersionJson(payload: String?)

    fun setDismissedUpdateVersionCode(versionCode: Int)

    fun setDismissedUpdateAtMs(epochMs: Long)
}

/**
 * Coordinates cached, non-blocking app version checks against
 * `GET /api/v1/app/version`.
 *
 * Strictly advisory (S1): background checks are TTL-gated (12h), errors fail
 * silently without retrying in a loop, and nothing on the alert delivery path
 * reads or blocks on this checker.
 */
class AppUpdateChecker(
    private val fetchAppVersion: suspend () -> Result<AppVersionDto>,
    private val settings: AppUpdateStorage,
    private val json: Json,
    private val scope: CoroutineScope,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        apiClient: QuakeApiClient,
        settings: AppSettingsRepository,
        json: Json,
        scope: CoroutineScope,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        nowMs: () -> Long = System::currentTimeMillis,
    ) : this(
        fetchAppVersion = { apiClient.fetchAppVersion() },
        settings = settings,
        json = json,
        scope = scope,
        currentVersionCode = currentVersionCode,
        nowMs = nowMs,
    )

    private val mutex = Mutex()

    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private val _isHydrated = MutableStateFlow(false)

    /** True once the initial cached update payload has been evaluated (for atomic startup UI). */
    val isHydrated: StateFlow<Boolean> = _isHydrated.asStateFlow()

    /**
     * Non-blocking update prompt for [id.web.quakealert.ui.main.MainScreen].
     * Required updates (`current < min_supported_version_code`) are always surfaced
     * and non-dismissible; optional updates are surfaced until dismissed for that
     * `latestVersionCode`. Emergency alert delivery remains unblocked.
     */
    val bannerUpdate: StateFlow<AppUpdateInfo?> =
        combine(_state, settings.dismissedUpdateVersionCode, settings.dismissedUpdateAtMs) { updateState, dismissedCode, dismissedAt ->
            val info = updateState.availableUpdate ?: return@combine null
            if (info.isRequired || info.latestVersionCode > (dismissedCode ?: 0)) {
                return@combine info
            }
            val snoozeExpired = dismissedAt == null || (nowMs() - dismissedAt) >= SNOOZE_DURATION_MS
            if (snoozeExpired) info else null
        }.stateIn(
            scope = scope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null,
        )

    init {
        scope.launch {
            try {
                hydrateFromCache()
            } finally {
                _isHydrated.value = true
            }
        }
    }

    private suspend fun hydrateFromCache() {
        val raw = runCatching { settings.readCachedAppVersionJson() }.getOrNull() ?: return
        val dto = runCatching { json.decodeFromString<AppVersionDto>(raw) }.getOrNull() ?: return
        val info = evaluateAppUpdate(dto, currentVersionCode)
        _state.update { it.copy(availableUpdate = info) }
    }

    /**
     * Checks `GET /api/v1/app/version` if the 12-hour cache TTL has expired.
     * Safe to call on every `ON_RESUME`.
     */
    suspend fun checkIfStale() {
        mutex.withLock {
            val lastCheck = runCatching { settings.readLastAppUpdateCheckMs() }.getOrNull()
            if (lastCheck != null && nowMs() - lastCheck < CHECK_TTL_MS) {
                hydrateFromCacheIfUnloaded()
                return
            }
            performFetchLocked(recordManualOutcome = false)
        }
    }

    /** Runs an immediate check (triggered manually from Settings). */
    suspend fun checkNow(): UpdateCheckOutcome = mutex.withLock {
        performFetchLocked(recordManualOutcome = true)
    }

    fun dismissOptionalUpdate(versionCode: Int) {
        settings.setDismissedUpdateVersionCode(versionCode)
        settings.setDismissedUpdateAtMs(nowMs())
    }

    private suspend fun hydrateFromCacheIfUnloaded() {
        if (_state.value.availableUpdate == null) {
            hydrateFromCache()
        }
    }

    private suspend fun performFetchLocked(recordManualOutcome: Boolean): UpdateCheckOutcome {
        _state.update { it.copy(isChecking = true) }
        return try {
            val result = fetchAppVersion()
            val dto = result.getOrNull()
            if (dto == null) {
                _state.update {
                    it.copy(
                        isChecking = false,
                        lastOutcome = if (recordManualOutcome) UpdateCheckOutcome.FAILED else it.lastOutcome,
                    )
                }
                return UpdateCheckOutcome.FAILED
            }

            val info = evaluateAppUpdate(dto, currentVersionCode)
            settings.setLastAppUpdateCheckMs(nowMs())
            settings.setCachedAppVersionJson(json.encodeToString(dto))
            val outcome =
                if (info != null) {
                    UpdateCheckOutcome.UPDATE_AVAILABLE
                } else {
                    UpdateCheckOutcome.UP_TO_DATE
                }
            _state.update {
                it.copy(
                    availableUpdate = info,
                    isChecking = false,
                    lastOutcome = if (recordManualOutcome) outcome else it.lastOutcome,
                )
            }
            outcome
        } catch (c: CancellationException) {
            _state.update { it.copy(isChecking = false) }
            throw c
        } catch (_: Throwable) {
            _state.update {
                it.copy(
                    isChecking = false,
                    lastOutcome = if (recordManualOutcome) UpdateCheckOutcome.FAILED else it.lastOutcome,
                )
            }
            UpdateCheckOutcome.FAILED
        }
    }

    companion object {
        const val CHECK_TTL_MS: Long = 15L * 60L * 1000L
        const val SNOOZE_DURATION_MS: Long = 24L * 60L * 60L * 1000L
    }
}
