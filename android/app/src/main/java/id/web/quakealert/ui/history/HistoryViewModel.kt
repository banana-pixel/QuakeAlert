// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.data.network.QuakeApiClient
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.data.network.mapper.toHistoryItems
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.resolveDisplayLanguage
import id.web.quakealert.ui.common.FilterSection
import id.web.quakealert.ui.common.QuakeFilter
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Hosts the [HistoryUiState] for the History screen and exposes it as a
 * [StateFlow] following unidirectional data flow. Events come from
 * `GET /api/v1/events` via [QuakeApiClient], already sorted newest-first by the
 * server.
 *
 * The persisted [UnitSystem] from [AppSettingsRepository] is folded into every
 * emission so the distance pills, the "Near" filter pill and the share text all
 * render the same unit the user picked in Settings.
 *
 * Sharing is deliberately absent here: firing `Intent.ACTION_SEND` needs a
 * `Context`, not app state, so it lives in [HistoryRoute] alongside the other
 * composition-local work — the same split [id.web.quakealert.ui.settings.SettingsRoute]
 * uses for opening external links.
 */
class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = AppSettingsRepository(application)

    private val apiClient = QuakeNetwork.from(application).apiClient

    private val networkMonitor = QuakeNetwork.from(application).networkMonitor

    private val _uiState = MutableStateFlow(HistoryUiState(isLoading = true))

    /** Language user strings render in; screens collect this for components. */
    val displayLang: StateFlow<DisplayLanguage> = repository.language
        .map { resolveDisplayLanguage(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DisplayLanguage.EN)

    /**
     * When the refresh indicator was last raised, on the elapsed-realtime clock.
     * Read in [load]'s `finally` to work out whether it has been visible long enough
     * to be retractable — see
     * [id.web.quakealert.ui.common.MIN_REFRESH_VISIBLE_MS].
     */
    private var refreshShownAtMs: Long = 0L
    private var lastSuccessfulLoadAtMs: Long = 0L

    val uiState: StateFlow<HistoryUiState> = combine(
        repository.unitSystem,
        _uiState,
    ) { unit, state ->
        state.copy(unitSystem = unit)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HistoryUiState(isLoading = true),
    )

    init {
        load()
        observeConnectivity()
        observeLanguage()
    }

    /**
     * Reloads the feed when the network comes back, so an outage that ends does not
     * leave the screen sitting on a stale error until someone taps Retry.
     *
     * Only on a regained-connectivity edge and only over an error state — see
     * [shouldReloadOnReconnect] for why a screen showing content is left alone.
     */
    private fun observeConnectivity() {
        viewModelScope.launch {
            networkMonitor.onlineRegained.collect {
                val state = _uiState.value
                val busy = state.isLoading || state.isRefreshing || state.isLoadingMore
                if (shouldReloadOnReconnect(isError = state.isError, isBusy = busy)) load()
            }
        }
    }

    /**
     * Re-runs the feed load after a failure, from
     * [id.web.quakealert.ui.common.QuakeErrorState]'s "Retry" action.
     */
    fun onRetry() {
        load()
    }

    /**
     * Re-renders the feed when the app language changes, so a switch in Settings
     * does not need an app restart: dates, relative ages and node counts are
     * baked into the rows at load time.
     *
     * As a refresh rather than a load — the rows stay on screen under the
     * indicator instead of flashing a skeleton for a change no request caused.
     * `drop(1)` skips the value replayed on collection: startup is not a change.
     */
    private fun observeLanguage() {
        viewModelScope.launch {
            displayLang.drop(1).collect { load(isRefresh = true) }
        }
    }

    /**
     * Re-queries page 0 from a pull-to-refresh gesture.
     *
     * Distinct from [load] in what it shows, not in what it fetches: the list the
     * user pulled stays on screen under the indicator instead of being replaced by a
     * skeleton, because a refresh that blanks the row someone was reading looks like
     * a failure.
     *
     * The flag is raised here, synchronously, rather than inside the coroutine
     * [load] launches: `PullToRefreshBox` retracts its indicator only on a true →
     * false transition it can observe, so the gesture must not be able to end
     * without one having started. See
     * [id.web.quakealert.ui.common.MIN_REFRESH_VISIBLE_MS].
     *
     * A gesture arriving while the *initial* load is still running is handed to that
     * load rather than dropped — it is a common thing to do while a skeleton is on
     * screen, and dropping it used to park the indicator forever, since nothing
     * would ever raise the flag it was waiting to see fall. A second pull during a
     * refresh is ignored: that gesture is already being served.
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
     * @param isRefresh routes the in-flight flag to [HistoryUiState.isRefreshing]
     *   instead of [HistoryUiState.isLoading], and keeps the current rows while the
     *   request runs.
     */
    fun refreshIfStale() {
        val state = _uiState.value
        if (state.isLoading || state.isRefreshing || state.isLoadingMore) return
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
                // Asked before anything is requested: "Near" with no fix has no query
                // behind it, so the screen says so instead of showing a national feed
                // under a pill that reads "Near".
                //
                // Inside the try, not before it: this reads the session store, which
                // can fail like any other I/O, and a throw here used to escape the
                // state machine entirely — leaving isRefreshing set with onRefresh
                // refusing to start again, i.e. an indicator that spins forever.
                if (needsPosition()) {
                    _uiState.update {
                        it.copy(
                            items = emptyList(),
                            hasMore = false,
                            needsPosition = true,
                        )
                    }
                    return@launch
                }
                val items = fetchPage(offset = 0)
                _uiState.update {
                    it.copy(
                        items = items,
                        hasMore = items.size >= PAGE_SIZE,
                    )
                }
            } catch (cancellation: CancellationException) {
                // Never treat scope cancellation as a load failure — rethrow so the
                // coroutine machinery sees it and the screen keeps its last state.
                throw cancellation
            } catch (throwable: Throwable) {
                // A failed *refresh* keeps the rows it could not replace: the error
                // screen is for having nothing to show, and after a pull there is
                // still a list. Only a refresh over an empty list surfaces it.
                val hadContent = isRefresh && _uiState.value.items.isNotEmpty()
                // Logged whether or not it is shown: the raw cause never reaches the
                // screen, so this is the only place it survives for a bug report.
                Log.w(TAG, "could not load history", throwable)
                val narrowed = _uiState.value.filter.isNarrowed(FilterSection.HISTORY)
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
                // The single owner of every in-flight flag, so no exit path can leave
                // one set: the early return above, an unclassified throw, and scope
                // cancellation all pass through here. Runs before the rethrown
                // CancellationException propagates, so the flag clears without
                // swallowing the cancellation.
                //
                // The hold is what makes the indicator retract at all when the answer
                // came back inside a single frame; skipped on cancellation, where
                // there is no indicator left to be seen and no reason to delay
                // teardown. See MIN_REFRESH_VISIBLE_MS for the mechanics.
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
     * Appends the next page, from the list scrolling near its end.
     *
     * Guarded on three conditions rather than one: a page already in flight, a
     * previous page that came back short, and the initial load still running. The
     * scroll listener fires on every frame near the bottom, so an unguarded call
     * would issue a dozen identical requests.
     */
    fun onLoadMore() {
        val state = _uiState.value
        if (state.isLoading || state.isLoadingMore || !state.hasMore) return
        if (state.needsPosition) return

        _uiState.update { it.copy(isLoadingMore = true) }
        viewModelScope.launch {
            try {
                val page = fetchPage(offset = _uiState.value.items.size)
                _uiState.update { current ->
                    current.copy(
                        // De-duplicated by id: a new confirmed event shifts the
                        // server's window while the user scrolls, which would
                        // otherwise re-append the row that moved onto this page.
                        items = (current.items + page).distinctBy { item -> item.id },
                        hasMore = page.size >= PAGE_SIZE,
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (throwable: Throwable) {
                // A failed *append* keeps the list and stops paging rather than
                // replacing content the user is reading with an error screen.
                Log.w(TAG, "could not load more history", throwable)
                _uiState.update { it.copy(hasMore = false) }
            } finally {
                // Same single owner as [load]: a set isLoadingMore blocks every
                // further page, so no exit path may leave it behind.
                _uiState.update { it.copy(isLoadingMore = false) }
            }
        }
    }

    /**
     * Fetches one page of confirmed events and maps it to the display model.
     *
     * `getOrThrow()` re-raises the client's [Result] failure so the callers' single
     * `try`/`catch` stays the only place that turns a failure into UI state — an
     * [id.web.quakealert.data.network.ApiException] carries the server's own copy,
     * which is what the error screen shows.
     *
     * Every criterion is applied server-side — the `range_km` / `latitude` /
     * `longitude` trio for "Near", `min_pga` for the intensity bucket, `since` for
     * the time window — so the filter narrows the *query* rather than hiding rows
     * from a page that was already fetched. That is not only cheaper: filtering a
     * 20-item page down to two locally would read as "no more data" to the screen's
     * prefetch and stall pagination.
     *
     * A radius is only ever sent in "Near" mode, and [needsPosition] has already
     * stopped that mode from reaching here without a fix, so the spatial trio is
     * either complete or absent. It is never half-sent, which is what the server
     * answers 400 to.
     */

    /**
     * Whether the current filter asks a question the device cannot answer: "Near"
     * measured from a position that has never been synced.
     *
     * Read from the session store rather than tracked as state, because the position
     * can be synced from Settings while this screen sits in the background, and a
     * cached "no" would keep the sync-prompt up after the user did exactly what it
     * asked.
     */
    private suspend fun needsPosition(): Boolean = _uiState.value.filter.needsPosition(
        hasPosition = apiClient.currentUserLocation() != null,
    )

    private suspend fun fetchPage(offset: Int): List<QuakeHistoryItem> {
        val userLocation = apiClient.currentUserLocation()
        val lang = resolveDisplayLanguage(runCatching { repository.language.first() }.getOrNull())
        val filter = _uiState.value.filter
        val near = filter.mode == QuakeFilter.NEAR
        return apiClient.fetchEvents(
            limit = PAGE_SIZE,
            offset = offset,
            rangeKm = filter.eventsRadiusKm,
            center = userLocation.takeIf { near },
            minPgaGal = filter.minPgaGal,
            since = filter.since(),
        ).getOrThrow().toHistoryItems(userLocation, locale = lang.locale())
    }

    /**
     * Adopts the shared filter and re-queries from page 0.
     *
     * Pushed in by [HistoryRoute] from
     * [id.web.quakealert.ui.common.QuakeFilterViewModel] rather than owned here, so
     * the Sensors tab answers the same question without either tab knowing about the
     * other. A reload rather than a local re-filter: the pages already held were
     * selected by the server under the *previous* criteria.
     *
     * The rows are dropped before the reload because they no longer answer the
     * question being asked; the screen shows its skeleton for the moment it takes to
     * fetch a page that does.
     */
    fun applyFilter(filter: QuakeFilterState) {
        if (_uiState.value.filter == filter) return
        _uiState.update { it.copy(filter = filter, items = emptyList(), hasMore = false) }
        load()
    }

    /**
     * Raises the [id.web.quakealert.ui.common.QuakeEventDetailModalDialog] overlay for the tapped card, from either
     * the card body or its trailing "see more" bar.
     */
    fun onSeeMoreClicked(item: QuakeHistoryItem) {
        _uiState.update { it.copy(selectedEvent = item) }
    }

    /**
     * Closes the Earthquake Details overlay. Called for every dismissal path — the
     * close (X) button, a back press and a tap outside the card.
     */
    fun onDetailDismissed() {
        _uiState.update { it.copy(selectedEvent = null) }
    }

    private companion object {
        const val TAG = "HistoryViewModel"

        /**
         * Page size for the feed. The contract caps `limit` at 100; 20 is the
         * server's own default and comfortably more than one screenful.
         */
        const val PAGE_SIZE = 20
    }
}
