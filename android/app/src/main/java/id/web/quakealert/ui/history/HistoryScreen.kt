// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import id.web.quakealert.data.network.ServerHealth
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.common.FilterSection
import id.web.quakealert.ui.common.GenericErrorCopy
import id.web.quakealert.ui.common.QuakeAppBar
import id.web.quakealert.ui.common.QuakeErrorState
import id.web.quakealert.ui.common.QuakeEventDetailModalDialog
import id.web.quakealert.ui.common.QuakeFilter
import id.web.quakealert.ui.common.QuakeFilterDialog
import id.web.quakealert.ui.common.QuakeFilterRow
import id.web.quakealert.ui.common.QuakeFilterState
import id.web.quakealert.ui.common.QuakeFilterViewModel
import id.web.quakealert.ui.common.QuakeNoDataState
import id.web.quakealert.ui.common.QuakeNoPositionState
import id.web.quakealert.ui.common.QuakePullToRefreshIndicator
import id.web.quakealert.ui.common.QuakeSkeletonList
import id.web.quakealert.ui.common.StateStrings
import id.web.quakealert.ui.common.fadingEdges
import id.web.quakealert.ui.common.filterStrings
import id.web.quakealert.ui.common.stateStrings
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.QuakeAlertTheme
import id.web.quakealert.ui.theme.TextPrimary

/**
 * Stateful entry point that connects [HistoryViewModel] to the stateless
 * [HistoryScreen]. Kept thin so the presentation layer stays testable.
 *
 * Sharing lives here rather than in the ViewModel: launching a chooser needs the
 * composition-local [LocalContext], not app state. The same lambda serves the list
 * card's share button and the detail overlay's "Share" action, so both emit the
 * identical [toShareText] payload.
 */
@Composable
fun HistoryRoute(
    health: ServerHealth,
    onSyncLocation: () -> Unit,
    onOpenUpdates: () -> Unit = {},
    showTopBar: Boolean = true,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    viewModel: HistoryViewModel = viewModel(),
    filterViewModel: QuakeFilterViewModel = viewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lang by viewModel.displayLang.collectAsStateWithLifecycle()
    val strings = remember(lang) { historyStrings(lang) }
    val stateCopy = remember(lang) { stateStrings(lang) }

    // The filter is owned by an Activity-scoped ViewModel shared with the Sensors
    // tab, so both answer the same question; it is pushed *into* this tab rather
    // than read by it, which keeps HistoryViewModel unaware that a second tab
    // exists. Re-runs on change only, and applyFilter no-ops on an equal value, so
    // a recomposition cannot re-query.
    val filter by filterViewModel.filter.collectAsStateWithLifecycle()
    val isSheetOpen by filterViewModel.isSheetOpen.collectAsStateWithLifecycle()
    LaunchedEffect(filter) { viewModel.applyFilter(filter) }
    LifecycleResumeEffect(Unit) {
        viewModel.refreshIfStale()
        onPauseOrDispose { }
    }

    val context = LocalContext.current
    val shareEvent: (QuakeHistoryItem) -> Unit = remember(context, lang, uiState.unitSystem) {
        { item ->
            // startActivity throws when no app on the device can receive the
            // intent. Swallow it so a missing target leaves the screen (and any
            // open overlay) exactly as it was instead of crashing the app.
            runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "QuakeAlert: ${item.location}")
                    putExtra(Intent.EXTRA_TEXT, item.toShareText(uiState.unitSystem, lang))
                }
                context.startActivity(Intent.createChooser(send, strings.shareChooser))
            }
        }
    }

    HistoryScreen(
        uiState = uiState,
        health = health,
        lang = lang,
        strings = strings,
        stateCopy = stateCopy,
        onOpenUpdates = onOpenUpdates,
        onModeSelected = filterViewModel::onModeSelected,
        onFilterSheetClicked = filterViewModel::onSheetOpened,
        onFiltersReset = filterViewModel::onFiltersReset,
        onShareClicked = shareEvent,
        onSeeMoreClicked = viewModel::onSeeMoreClicked,
        onDetailDismissed = viewModel::onDetailDismissed,
        onRetry = viewModel::onRetry,
        onSyncLocation = onSyncLocation,
        onRefresh = viewModel::onRefresh,
        onLoadMore = viewModel::onLoadMore,
        showTopBar = showTopBar,
        listState = listState,
        modifier = modifier,
    )

    if (isSheetOpen) {
        QuakeFilterDialog(
            filter = filter,
            sections = FilterSection.HISTORY,
            unitSystem = uiState.unitSystem,
            lang = lang,
            onDismiss = filterViewModel::onSheetDismissed,
            onApply = filterViewModel::onCriteriaApplied,
            onReset = {
                filterViewModel.onFiltersReset()
                filterViewModel.onSheetDismissed()
            },
        )
    }
}

/**
 * Stateless History screen (Figma node 1:701). Structure, top → bottom:
 *  1. A static header [Column] pinned to the top: shared [QuakeAppBar] +
 *     [QuakeFilterRow].
 *  2. A weighted body filling the remaining space between the filter row and the
 *     bottom navigation bar, inside a [PullToRefreshBox]. It renders exactly one of
 *     four states, driven by [HistoryUiState]: [QuakeSkeletonList],
 *     [QuakeErrorState], [QuakeNoDataState] or the [LazyColumn] of cards, whose
 *     bounds carry a soft vertical fading edge (shared [fadingEdges]) so cards
 *     dissolve in/out at the scroll bounds. Keeping the header outside the branch
 *     means the title, badge and filters stay put as the state changes instead of
 *     the whole screen flashing.
 *  3. The [QuakeEventDetailModalDialog] overlay (Figma node 123:743), raised whenever
 *     [HistoryUiState.selectedEvent] is non-null. It is a sibling of the list
 *     rather than a child so the dialog window is never affected by the list's
 *     scroll state or fade.
 *
 * The header and fade are shared with the Sensors screen via [ui.common] so both
 * screens stay visually and behaviourally consistent. All state and events are
 * hoisted to the caller ([HistoryRoute] / [HistoryViewModel]), including
 * [listState] — hoisted to [id.web.quakealert.ui.main.MainScreen] so the scroll
 * position survives tab switches, rotation and process death.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    uiState: HistoryUiState,
    health: ServerHealth = ServerHealth.HEALTHY,
    lang: DisplayLanguage = DisplayLanguage.EN,
    strings: HistoryStrings = historyStrings(lang),
    stateCopy: StateStrings = stateStrings(lang),
    onOpenUpdates: () -> Unit = {},
    onModeSelected: (QuakeFilter) -> Unit,
    onShareClicked: (QuakeHistoryItem) -> Unit,
    onSeeMoreClicked: (QuakeHistoryItem) -> Unit,
    onDetailDismissed: () -> Unit,
    onRetry: () -> Unit,
    onSyncLocation: () -> Unit = {},
    onFilterSheetClicked: (() -> Unit)? = null,
    onFiltersReset: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onLoadMore: () -> Unit = {},
    showTopBar: Boolean = true,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = Dimens.ScreenHorizontalPadding),
    ) {
        // --- Static header ---------------------------------------------------
        if (showTopBar) {
            QuakeAppBar(title = strings.appBar, health = health, onUpdatesClicked = onOpenUpdates, lang = lang)
        }

        QuakeFilterRow(
            filter = uiState.filter,
            sections = FilterSection.HISTORY,
            unitSystem = uiState.unitSystem,
            strings = filterStrings(lang),
            onModeSelected = onModeSelected,
            onFilterSheetClicked = onFilterSheetClicked,
            modifier = Modifier.padding(top = Dimens.HeaderSectionGap),
        )

        // Paginate from the scroll position rather than from the last item's
        // composition: derivedStateOf recomputes only when the trailing index
        // crosses the threshold, so onLoadMore is called once per page instead of
        // once per frame. The ViewModel guards the duplicate case regardless.
        val shouldLoadMore by remember(listState, uiState.items.size) {
            derivedStateOf {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                uiState.items.isNotEmpty() &&
                    lastVisible >= uiState.items.size - LOAD_MORE_THRESHOLD
            }
        }
        LaunchedEffect(shouldLoadMore) {
            if (shouldLoadMore) onLoadMore()
        }

        // --- Body: pull-to-refresh over loading / error / empty / content ----
        // The refresh gesture wraps *all four* states, not just the list: a user
        // looking at an error or an empty feed is exactly the user most likely to
        // pull, and sending them to the Retry button instead would be arbitrary.
        val pullState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = uiState.isRefreshing,
            onRefresh = onRefresh,
            state = pullState,
            indicator = {
                QuakePullToRefreshIndicator(
                    state = pullState,
                    isRefreshing = uiState.isRefreshing,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .zIndex(-1f),
                )
            },
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // PullToRefreshBox does not clip, and the body below is translated by
                // up to PullElasticDistance during a pull — without this the list
                // would paint over the bottom navigation bar as the finger moves.
                .clipToBounds(),
        ) {
            // Elastic follow-through: the body tracks the finger instead of sitting
            // still under a floating indicator. Read inside graphicsLayer so the pull
            // invalidates only the draw phase — no recomposition per frame — and
            // applied outside fadingEdges() so the fade travels with the content
            // rather than staying pinned to the untranslated bounds.
            val bodyModifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = pullState.distanceFraction * Dimens.PullElasticDistance.toPx()
                }

            when {
                uiState.isLoading -> QuakeSkeletonList(
                    loadingLabel = strings.loading,
                    modifier = bodyModifier.padding(top = Dimens.CardListTopPadding),
                )

                uiState.isError -> QuakeErrorState(
                    copy = uiState.errorCopy ?: GenericErrorCopy,
                    onRetry = onRetry,
                    modifier = bodyModifier,
                    // Offered only for a rejected query, and only by the copy: a
                    // filter the server refused is the one failure the user can
                    // resolve themselves.
                    onResetFilters = onFiltersReset,
                    retryLabel = stateCopy.retry,
                    resetFiltersLabel = stateCopy.resetFilters,
                )

                // Checked before the empty branch: with no fix there was no query,
                // so calling it "no data" would blame the network for a question
                // that was never asked.
                uiState.needsPosition -> QuakeNoPositionState(
                    onSyncLocation = onSyncLocation,
                    modifier = bodyModifier,
                    noPosition = stateCopy.noPosition,
                    noPositionSub = stateCopy.noPositionSub,
                    syncLocationLabel = stateCopy.syncLocation,
                    orAddSensorLabel = stateCopy.orAddSensor,
                )

                // An empty feed under a filter is a different statement from an
                // empty feed as such, so the card names the criteria that excluded
                // everything instead of implying nothing ever happened.
                uiState.items.isEmpty() -> QuakeNoDataState(
                    filterSummary = uiState.filter.summary(
                        unitSystem = uiState.unitSystem,
                        sections = FilterSection.HISTORY,
                        lang = lang,
                    ),
                    onResetFilters = onFiltersReset,
                    modifier = bodyModifier,
                    noHistory = stateCopy.noHistory,
                    noHistorySub = stateCopy.noHistorySub,
                    noDataAvailable = stateCopy.noDataAvailable,
                    noDataFiltered = stateCopy.noDataFiltered,
                    resetFiltersLabel = stateCopy.resetFilters,
                )

                else -> LazyColumn(
                    state = listState,
                    modifier = bodyModifier.fadingEdges(),
                    contentPadding = PaddingValues(
                        top = Dimens.CardListTopPadding,
                        bottom = Dimens.CardListBottomPadding,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Dimens.CardListSpacing),
                ) {
                    items(
                        items = uiState.items,
                        key = { it.id },
                        contentType = { "QuakeHistoryCard" },
                    ) { item ->
                        QuakeHistoryCard(
                            item = item,
                            unitSystem = uiState.unitSystem,
                            onShareClicked = { onShareClicked(item) },
                            onSeeMoreClicked = { onSeeMoreClicked(item) },
                            lang = lang,
                        )
                    }

                    // Spinner only while a page is actually in flight: a permanent
                    // footer would read as "more exists" even on the last page.
                    if (uiState.isLoadingMore) {
                        item(key = "history-load-more", contentType = "QuakeHistoryFooter") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = Dimens.CardListSpacing),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(Dimens.SyncRefreshIconSize),
                                    color = TextPrimary,
                                    strokeWidth = Dimens.BorderMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // --- Earthquake Details overlay (Figma node 123:743) ---------------------
    uiState.selectedEvent?.let { event ->
        QuakeEventDetailModalDialog(
            event = event,
            unitSystem = uiState.unitSystem,
            lang = lang,
            onDismiss = onDetailDismissed,
            onShare = { onShareClicked(event) },
            title = strings.detailTitle,
        )
    }
}

/**
 * How close to the end of the loaded pages the scroll must come before the next
 * page is requested — far enough that the request usually completes before the
 * user reaches the bottom.
 */
private const val LOAD_MORE_THRESHOLD = 3

/**
 * What a screen reader announces while the skeleton is up. A skeleton conveys
 * "loading" visually and nothing at all otherwise, so the copy the spinner used to
 * show is spoken instead. Now owned by [HistoryStrings.loading].
 */

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(items = previewItems),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenWithDetailPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(
                items = previewItems,
                selectedEvent = previewItems.last(),
            ),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenLoadingPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(isLoading = true),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenEmptyPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenNoPositionPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(
                needsPosition = true,
                filter = QuakeFilterState(mode = QuakeFilter.NEAR),
            ),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun HistoryScreenErrorPreview() {
    QuakeAlertTheme {
        HistoryScreen(
            uiState = HistoryUiState(
                isError = true,
                errorCopy = GenericErrorCopy,
            ),
            onModeSelected = {},
            onShareClicked = {},
            onSeeMoreClicked = {},
            onDetailDismissed = {},
            onRetry = {},
        )
    }
}

/** Shared preview fixture for both History previews. */
private val previewItems = listOf(
    QuakeHistoryItem(
        id = "1",
        intensity = "VII",
        severity = MmiSeverity.MODERATE,
        location = "Bandung, West Java, ID",
        date = "20 Jun 2026",
        time = "07:19:18 WIB",
        distanceKm = 20,
        relativeTime = "2 months ago",
        pgaLabel = "61.5 gal",
        reportingNodesLabel = "3 stations",
        coordinates = "-6.91750, 107.61910",
        latitude = -6.91750,
        longitude = 107.61910,
    ),
    QuakeHistoryItem(
        id = "2",
        intensity = "IX",
        severity = MmiSeverity.SEVERE,
        location = "Lembang, West Java, ID",
        date = "16 Jun 2026",
        time = "04:43:19 WIB",
        distanceKm = 60,
        relativeTime = "2 months ago",
        pgaLabel = "142.0 gal",
        reportingNodesLabel = "7 stations",
        coordinates = "-6.81180, 107.61760",
        latitude = -6.81180,
        longitude = 107.61760,
    ),
)
