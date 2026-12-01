// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.sensors

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.data.network.QuakeApiClient
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.mapper.toStationItems
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.SafetyPolicy
import id.web.quakealert.domain.resolveDisplayLanguage
import id.web.quakealert.ui.common.FilterSection
import id.web.quakealert.ui.common.QuakeFilterState
import id.web.quakealert.ui.common.errorCopy
import id.web.quakealert.ui.common.remainingRefreshHoldMs
import id.web.quakealert.ui.common.shouldReloadOnReconnect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The slice of [roll] that survives the station-status criterion.
 *
 * An extension rather than a method on [QuakeFilterState] because the display model
 * lives in this package: `ui.common` must not learn about `ui.sensors` types just to
 * answer a question about them. [QuakeFilterState.acceptsStation] is the criterion;
 * this is only where it meets the list.
 */
private fun QuakeFilterState.narrow(
    roll: List<SensorStationItem>,
): List<SensorStationItem> = roll.filter { acceptsStation(it.status == SensorStatus.ONLINE) }

/**
 * Hosts the [SensorsUiState] for the Sensors screen and exposes it as a
 * [StateFlow] following unidirectional data flow. Stations come from
 * `GET /api/v1/sensors` via [id.web.quakealert.data.network.QuakeApiClient].
 *
 * The persisted [UnitSystem] from [AppSettingsRepository] is folded into every
 * emission so the map's range badge and the "Near" filter pill render the same
 * unit the user picked in Settings.
 */
class SensorsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = AppSettingsRepository(application)

    private val apiClient = QuakeNetwork.from(application).apiClient

    private val networkMonitor = QuakeNetwork.from(application).networkMonitor

    private val _uiState = MutableStateFlow(SensorsUiState(isLoading = true))

    /** Language user strings render in; screens collect this for components. */
    val displayLang: StateFlow<DisplayLanguage> = repository.language
        .map { resolveDisplayLanguage(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DisplayLanguage.EN)

    /**
     * When the refresh indicator was last raised, on the elapsed-realtime clock; read
     * in [load]'s `finally`. See
     * [id.web.quakealert.ui.common.MIN_REFRESH_VISIBLE_MS].
     */
    private var refreshShownAtMs: Long = 0L
    private var lastSuccessfulLoadAtMs: Long = 0L

    /**
     * The roll exactly as `/sensors` returned it, before the station-status
     * criterion narrows it.
     *
     * Kept because that criterion is answered locally: the response already carries
     * each station's status, so switching between "Online only" and "All stations"
     * must not cost a request, and the map's coverage count must keep counting the
     * whole roll rather than the slice on screen.
     */
    private var roll: List<SensorStationItem> = emptyList()

    val uiState: StateFlow<SensorsUiState> = combine(
        repository.unitSystem,
        _uiState,
    ) { unit, state ->
        state.copy(unitSystem = unit)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SensorsUiState(isLoading = true),
    )

    init {
        load()
        observeConnectivity()
        observeLanguage()
    }

    /**
     * Reloads the station roll when the network comes back, matching the History tab:
     * an outage that ends should not leave a stale error on screen until someone taps
     * Retry. See [shouldReloadOnReconnect] for why only an error state qualifies.
     */
    private fun observeConnectivity() {
        viewModelScope.launch {
            networkMonitor.onlineRegained.collect {
                val state = _uiState.value
                val busy = state.isLoading || state.isRefreshing
                if (shouldReloadOnReconnect(isError = state.isError, isBusy = busy)) load()
            }
        }
    }

    /**
     * Re-runs the station-roll load after a failure, from
     * [id.web.quakealert.ui.common.QuakeErrorState]'s "Retry" action.
     */
    fun onRetry() {
        load()
    }

    /**
     * Re-renders the roll when the app language changes, so a switch in Settings
     * does not need an app restart. As a refresh — the rows stay on screen under
     * the indicator. `drop(1)` skips the value replayed on collection.
     */
    private fun observeLanguage() {
        viewModelScope.launch {
            displayLang.drop(1).collect { load(isRefresh = true) }
        }
    }

    /**
     * Re-queries the station roll from a pull-to-refresh gesture.
     *
     * Distinct from [load] in what it shows, not in what it fetches: the roll the
     * user pulled stays on screen under the indicator instead of being replaced by a
     * skeleton, because a refresh that blanks the list looks like a failure.
     *
     * Flag-raising and gesture handoff follow the History tab exactly — see
     * [id.web.quakealert.ui.history.HistoryViewModel.onRefresh] and
     * [id.web.quakealert.ui.common.MIN_REFRESH_VISIBLE_MS]: the flag is raised
     * synchronously so the gesture cannot end without a transition
     * `PullToRefreshBox` can observe, a pull during the initial load is handed to
     * that load rather than dropped, and a second pull mid-refresh is ignored.
     */
    fun onRefresh() {
        val state = _uiState.value
        if (state.isRefreshing) return
        refreshShownAtMs = SystemClock.elapsedRealtime()
        _uiState.update { it.copy(isRefreshing = true) }
        if (state.isLoading) return
        load(isRefresh = true)
    }

    /**
     * Single entry point into the loading → content / error state machine, used by
     * the initial load, [onRetry] and [onRefresh].
     *
     * @param isRefresh routes the in-flight flag to [SensorsUiState.isRefreshing]
     *   instead of [SensorsUiState.isLoading], and keeps the current stations while
     *   the request runs.
     */
    fun refreshIfStale() {
        val state = _uiState.value
        if (state.isLoading || state.isRefreshing) return
        if (lastSuccessfulLoadAtMs <= 0L) return
        if (SystemClock.elapsedRealtime() - lastSuccessfulLoadAtMs < 5 * 60 * 1_000L) return
        load(isRefresh = true, silent = true)
    }

    private fun load(isRefresh: Boolean = false, silent: Boolean = false) {
        viewModelScope.launch {
            if (!silent) {
                _uiState.update {
                    it.copy(
                        isLoading = !isRefresh,
                        isRefreshing = isRefresh,
                        isError = false,
                        errorCopy = null,
                        needsPosition = false,
                    )
                }
            }
            try {
                val userLocation = apiClient.currentUserLocation()
                if (userLocation == null) {
                    // Checked before the request, not after an empty answer: with no
                    // stored position the endpoint returns an empty roll in every
                    // mode, and "no sensors here" would be an answer to a question
                    // nobody asked.
                    roll = emptyList()
                    _uiState.update {
                        it.copy(
                            needsPosition = true,
                            sensors = emptyList(),
                            overview = it.overview.copy(sensorCount = 0),
                        )
                    }
                    return@launch
                }
                val snapshot = apiClient.fetchSensors(rangeKm = effectiveRangeKm()).getOrThrow()
                roll = snapshot.nodes.toStationItems()
                val locationLabel = userLocation?.locationName?.takeIf { it.isNotBlank() }
                _uiState.update { state ->
                    val narrowed = state.filter.narrow(roll)
                    state.copy(
                        sensors = narrowed,
                        // A selection cannot survive a station leaving the roll:
                        // the dot is gone, so keeping the id would point the camera
                        // at nothing and mark a row that is no longer there.
                        selectedStationId = state.selectedStationId
                            ?.takeIf { id -> narrowed.any { it.id == id } },
                        // The map badge carries the server's own active count —
                        // trusted stations reporting in range — rather than a
                        // client-side recount of the (possibly narrowed) roll. The
                        // two agree today, but the envelope is the wire-level truth
                        // and pending nodes must never read as coverage.
                        overview = state.overview.copy(
                            sensorCount = snapshot.activeSensorsCount,
                            locationLabel = locationLabel ?: state.overview.locationLabel,
                            // The radius the *user* chose, which is null in "All":
                            // the request still measures from the stored position,
                            // but the badge must not print the endpoint ceiling as
                            // though it were a choice.
                            rangeKm = state.filter.sensorsRadiusKm,
                            geofenceFraction = geofenceFraction(effectiveRangeKm()),
                            // Left at the previous value when the position is
                            // unknown, so a transient null does not blank a basemap
                            // that was already centred correctly.
                            latitude = userLocation?.latitude ?: state.overview.latitude,
                            longitude = userLocation?.longitude ?: state.overview.longitude,
                        ),
                    )
                }
            } catch (cancellation: CancellationException) {
                // Never treat scope cancellation as a load failure — rethrow so the
                // coroutine machinery sees it and the screen keeps its last state.
                throw cancellation
            } catch (throwable: Throwable) {
                // A failed *refresh* keeps the roll it could not replace: the error
                // screen is for having nothing to show, and after a pull there is
                // still a list. Only a refresh over an empty roll surfaces it.
                val hadContent = isRefresh && _uiState.value.sensors.isNotEmpty()
                // Logged whether or not it is shown: the raw cause never reaches the
                // screen, so this is the only place it survives for a bug report.
                Log.w(TAG, "could not load the sensor roll", throwable)
                val narrowed = _uiState.value.filter.isNarrowed(FilterSection.SENSORS)
                _uiState.update {
                    it.copy(
                        isError = !hadContent,
                        errorCopy = if (hadContent) {
                            null
                        } else {
                            errorCopy(throwable, isNarrowed = narrowed, lang = displayLang.value)
                        },
                    )
                }
            } finally {
                // The single owner of both in-flight flags, so no exit path can leave
                // one set — the no-position return, an unclassified throw, and scope
                // cancellation all pass through here. [onRefresh] refuses to start
                // while isRefreshing is set, so a flag left behind is a permanently
                // spinning indicator.
                //
                // The hold is what makes the indicator retract when the answer came
                // back inside a single frame — the no-position return above answers
                // without a request at all. Skipped on cancellation, where there is no
                // indicator left to see. See MIN_REFRESH_VISIBLE_MS for the mechanics.
                if (_uiState.value.isRefreshing && isActive) {
                    delay(remainingRefreshHoldMs(SystemClock.elapsedRealtime() - refreshShownAtMs))
                }
                if (!_uiState.value.isError) {
                    lastSuccessfulLoadAtMs = SystemClock.elapsedRealtime()
                }
                _uiState.update { it.copy(isLoading = false, isRefreshing = false) }
            }
        }
    }

    /**
     * Fetches the station roll and maps it to the display model.
     *
     * `getOrThrow()` re-raises the client's [Result] failure so the `try`/`catch`
     * above stays the single place that turns a failure into UI state. Unlike the
     * events feed this endpoint *requires* a token, so a failed bootstrap surfaces
     * here as the same error state.
     */

    /**
     * The radius sent as `range_km`.
     *
     * "All" is not "unfiltered": the endpoint always measures from the position the
     * server holds, so the widest honest answer is its own 500 km ceiling — which is
     * also why "Near" uses [QuakeFilterState.sensorsRadiusKm] rather than the raw
     * choice: a 1000 km browse radius is legal on `/events` and rejected here, so it
     * is clamped, and the sheet says so rather than letting the tab quietly answer a
     * narrower question than the one on screen.
     */
    private fun effectiveRangeKm(): Int = _uiState.value.filter.sensorsRadiusKm ?: QuakeApiClient.MAX_SENSOR_RANGE_KM

    /** Coverage circle radius as a fraction of the map card, matching Settings. */
    private fun geofenceFraction(rangeKm: Int): Float {
        val span = (MAP_RANGE_CEILING_KM - SafetyPolicy.SENSORS_NEAR_RADIUS_KM).toFloat()
        val progress = (rangeKm - SafetyPolicy.SENSORS_NEAR_RADIUS_KM)
            .coerceAtLeast(0) / span
        return MIN_GEOFENCE_FRACTION +
            progress.coerceIn(0f, 1f) * (MAX_GEOFENCE_FRACTION - MIN_GEOFENCE_FRACTION)
    }

    /**
     * Adopts the shared filter, re-narrowing the roll and re-querying it when the
     * radius changed.
     *
     * Pushed in by [SensorsRoute] from
     * [id.web.quakealert.ui.common.QuakeFilterViewModel], the same instance the
     * History tab reads, so switching tabs never changes the question being asked.
     *
     * Only the radius reaches `/sensors`, and the sheet offers this tab nothing else
     * that could: a station has no intensity and no time of occurrence, so those
     * criteria are not shown here rather than silently ignored.
     *
     * The radius is applied server-side (`ST_DWithin` around the stored position),
     * so it re-queries rather than hiding rows: a station omitted from the wide page
     * cannot be recovered locally, and distance is not in the response. Station
     * status is the opposite case and is applied locally.
     */
    fun applyFilter(filter: QuakeFilterState) {
        val current = _uiState.value.filter
        if (current == filter) return
        _uiState.update { state ->
            val narrowed = filter.narrow(roll)
            state.copy(
                filter = filter,
                sensors = narrowed,
                // Same reason as in [load]: a status filter that hides the selected
                // station must not leave the map pointed at it.
                selectedStationId = state.selectedStationId
                    ?.takeIf { id -> narrowed.any { it.id == id } },
            )
        }
        // Only the radius is answered by the server. A station-status change is a
        // question about the roll already in hand, so re-querying for it would blank
        // the list and spend a request to reach the same rows.
        if (filter.sensorsRadiusKm != current.sensorsRadiusKm) load()
    }

    /**
     * Selects the tapped station, which recentres the map on its dot.
     *
     * Tapping the selected row again clears the selection and returns the camera to
     * the device position — the same gesture out as in, so there is no dead end and
     * no extra "clear" affordance to find.
     *
     * A station the server holds no coordinates for is not selectable: the row stays
     * tappable, but selecting it would move the camera nowhere and light up a dot
     * that was never drawn. Tapping one clears any existing selection instead, so
     * the map is never left pointed at a different station than the one just tapped.
     */
    fun onSensorClicked(item: SensorStationItem) {
        _uiState.update { state ->
            state.copy(
                selectedStationId = when {
                    !item.hasPosition -> null
                    state.selectedStationId == item.id -> null
                    else -> item.id
                },
            )
        }
    }

    /** Clears the selected station when leaving the Sensors tab. */
    fun clearSelection() {
        _uiState.update { state ->
            if (state.selectedStationId == null) state else state.copy(selectedStationId = null)
        }
    }

    private companion object {
        const val TAG = "SensorsViewModel"

        /** "All" spans the endpoint ceiling, so the circle is drawn against that. */
        const val MAP_RANGE_CEILING_KM = QuakeApiClient.MAX_SENSOR_RANGE_KM
        const val MIN_GEOFENCE_FRACTION = 0.35f
        const val MAX_GEOFENCE_FRACTION = 0.95f
    }
}
