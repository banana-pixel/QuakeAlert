// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.main

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import id.web.quakealert.R
import id.web.quakealert.domain.AppUpdateInfo
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.MissingPermission
import id.web.quakealert.ui.app.ServerHealthViewModel
import id.web.quakealert.ui.chat.ChatRoute
import id.web.quakealert.ui.common.LocalQuakeToast
import id.web.quakealert.ui.common.QuakeAppBar
import id.web.quakealert.ui.common.QuakeToastHost
import id.web.quakealert.ui.common.rememberQuakeToastState
import id.web.quakealert.ui.history.HistoryRoute
import id.web.quakealert.ui.sensors.SensorsRoute
import id.web.quakealert.ui.settings.SettingsRoute
import id.web.quakealert.ui.theme.BackgroundGradientBottom
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.CardSubtitle
import id.web.quakealert.ui.theme.CardSurface
import id.web.quakealert.ui.theme.CardTitle
import id.web.quakealert.ui.theme.ChipLabel
import id.web.quakealert.ui.theme.ConnectingBadgeFill
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.MmiOrange
import id.web.quakealert.ui.theme.MmiRed
import id.web.quakealert.ui.theme.MmiRedContainer
import id.web.quakealert.ui.theme.NavActiveFill
import id.web.quakealert.ui.theme.NavActiveText
import id.web.quakealert.ui.theme.NavBarBorder
import id.web.quakealert.ui.theme.NavBarFill
import id.web.quakealert.ui.theme.NavLabel
import id.web.quakealert.ui.theme.QuakeAlertTheme
import id.web.quakealert.ui.theme.TextPrimary
import id.web.quakealert.ui.theme.TextSecondary
import id.web.quakealert.ui.updates.UpdatesModalDialog
import id.web.quakealert.ui.warning.WarningRoute

/**
 * The five primary destinations shown in the bottom navigation (Figma bottom
 * bar). Each carries its own icon drawable.
 */
enum class MainDestination(
    @param:DrawableRes val icon: Int,
    val label: String,
) {
    HISTORY(R.drawable.ic_nav_history, "History"),
    SENSORS(R.drawable.ic_nav_sensors, "Sensors"),
    WARNING(R.drawable.ic_nav_warning, "Warning"),
    CHAT(R.drawable.ic_nav_chat, "Chat"),
    SETTINGS(R.drawable.ic_nav_settings, "Settings"),
    ;

    /** Bottom-navigation label in [lang]. Indonesian branch (B2). */
    fun label(lang: DisplayLanguage): String = if (lang == DisplayLanguage.ID) labelId() else label

    private fun labelId(): String = when (this) {
        HISTORY -> "Riwayat"
        SENSORS -> "Sensor"
        WARNING -> "Peringatan"
        CHAT -> "Chat"
        SETTINGS -> "Pengaturan"
    }
}

/**
 * Saver for the selected [MainDestination]. Persisting the enum's stable [Enum.name]
 * (rather than its ordinal, which would silently re-map if the tab order ever
 * changed) keeps the selection valid across configuration changes and process
 * death.
 */
private val MainDestinationSaver: Saver<MainDestination, String> = Saver(
    save = { it.name },
    restore = { name -> runCatching { MainDestination.valueOf(name) }.getOrNull() },
)

/**
 * Main app scaffold hosting the custom [QuakeBottomNavigation] and swapping the
 * body content for the currently selected [MainDestination].
 *
 * State survival (rotation + process death) is owned here rather than by the tabs:
 *  - the selected tab is held in [rememberSaveable] via [MainDestinationSaver], so
 *    a rotation or a process restart reopens the tab the user was on;
 *  - each destination's scroll position lives in a scroll state created
 *    *outside* [AnimatedContent] and passed down. `rememberLazyListState` is itself
 *    saveable, so those positions survive a rotation and process death — and,
 *    because they are not created inside the swapped-out content, they also survive
 *    switching away to another tab and back.
 *
 * Screen UI state (filters, open overlays, loaded data) is owned by each tab's
 * ViewModel, scoped to the host Activity's store, so it likewise outlives both tab
 * switches and configuration changes.
 *
 * The [Scaffold] disables its default window insets so the custom bars can own
 * their own inset handling: each screen applies its status-bar padding internally,
 * while [QuakeBottomNavigation] applies navigation-bar padding.
 *
 * Server health is hoisted here for the same reason as the scroll positions: it is
 * shared by all five tabs. One [ServerHealthViewModel] is collected once and the
 * resulting [id.web.quakealert.data.network.ServerHealth] is handed to every
 * route, so each tab's status badge is literally the same value rather than five
 * per-screen derivations that can disagree.
 *
 * The floating message host is hoisted here for a third reason: a report of what an
 * action did must not be part of the reporting screen's layout. Owned by the scaffold
 * and provided through [LocalQuakeToast], it floats above the bottom navigation on
 * every tab instead of reflowing a list it happens to be posted from.
 */
@Composable
fun MainScreen(
    modifier: Modifier = Modifier,
    onAddSensor: () -> Unit = {},
    serverHealthViewModel: ServerHealthViewModel = viewModel(),
    lang: DisplayLanguage = DisplayLanguage.EN,
    bannerUpdate: AppUpdateInfo? = null,
    onDismissOptionalUpdate: (Int) -> Unit = {},
    onOpenUpdateUrl: (String) -> Unit = {},
    alertsEnabled: Boolean = true,
    missingPermissions: List<MissingPermission> = emptyList(),
    isAlarmVolumeLow: Boolean = false,
    onEnableAlerts: () -> Unit = {},
    onAdjustVolume: () -> Unit = {},
    onDismissLowVolume: () -> Unit = {},
    openSettingsTrigger: Int = 0,
) {
    var selected by rememberSaveable(stateSaver = MainDestinationSaver) {
        mutableStateOf(MainDestination.HISTORY)
    }
    var lastHandledSettingsTrigger by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(openSettingsTrigger) {
        if (openSettingsTrigger > lastHandledSettingsTrigger) {
            lastHandledSettingsTrigger = openSettingsTrigger
            selected = MainDestination.SETTINGS
        }
    }

    // Collected at this single point: it is also what keeps the health monitor's
    // probe loop (and, through it, the shared alert socket) alive — the verdict the
    // badge reports is about the same channel an earthquake alert would arrive on,
    // on whichever tab the user is sitting.
    val health by serverHealthViewModel.health.collectAsStateWithLifecycle()

    // The Updates overlay lives here rather than in any one tab: its entry glyph
    // (Figma node 158-1645) sits in every tab's app bar next to the server-status
    // pill, and one host means one ViewModel instance no matter which bar opened it.
    var showUpdates by remember { mutableStateOf(false) }
    if (showUpdates) {
        UpdatesModalDialog(onDismiss = { showUpdates = false })
    }
    val openUpdates: () -> Unit = { showUpdates = true }

    // One hoisted scroll state per scrolling destination. Declared here so a tab
    // swap disposes the content but not its scroll position.
    val historyListState = rememberLazyListState()
    val sensorsListState = rememberLazyListState()
    val warningListState = rememberLazyListState()
    val chatListState = rememberLazyListState()
    // Settings scrolls a plain Column, not a lazy list: its sections are a fixed
    // set, and a LazyColumn would dispose the Sync Location card's MapView every
    // time it left the viewport.
    val settingsScrollState = rememberScrollState()

    val toastState = rememberQuakeToastState()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = BackgroundGradientBottom,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!alertsEnabled) {
                    AlertsDisabledBanner(
                        lang = lang,
                        onTurnOn = onEnableAlerts,
                    )
                } else if (missingPermissions.isNotEmpty() && selected != MainDestination.SETTINGS) {
                    ProtectionWarningBanner(
                        missingPermissions = missingPermissions,
                        lang = lang,
                        onFix = { selected = MainDestination.SETTINGS },
                    )
                } else if (isAlarmVolumeLow) {
                    LowVolumeBanner(
                        lang = lang,
                        onAdjust = onAdjustVolume,
                        onDismiss = onDismissLowVolume,
                    )
                }
                if (bannerUpdate != null) {
                    UpdateBanner(
                        update = bannerUpdate,
                        lang = lang,
                        onDownload = { onOpenUpdateUrl(bannerUpdate.downloadUrl) },
                        onDismissOptional = { onDismissOptionalUpdate(bannerUpdate.latestVersionCode) },
                    )
                }
                QuakeBottomNavigation(
                    selected = selected,
                    onSelect = { selected = it },
                    lang = lang,
                )
            }
        },
    ) { innerPadding ->
        CompositionLocalProvider(LocalQuakeToast provides toastState) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        // Reserve the bottom-bar space AND mark those insets consumed
                        // so a descendant's imePadding() subtracts the already-applied
                        // bottom offset instead of double-counting it (Rule A).
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding),
                ) {
                    // Hoisted above AnimatedContent so the announcement icon and health
                    // capsule stay stationary during tab transitions; only the title
                    // text cross-fades cleanly inside QuakeAppBar.
                    QuakeAppBar(
                        title = selected.label(lang),
                        health = health,
                        onUpdatesClicked = openUpdates,
                        lang = lang,
                        modifier = Modifier.padding(horizontal = Dimens.ScreenHorizontalPadding),
                    )

                    // Smooth, non-blocking destination transition (Rule D). Enter fades and
                    // subtly scales in; exit fades out faster so the incoming screen leads.
                    AnimatedContent(
                        targetState = selected,
                        transitionSpec = {
                            (
                                fadeIn(tween(260, easing = LinearOutSlowInEasing)) +
                                    scaleIn(initialScale = 0.985f, animationSpec = tween(260, easing = LinearOutSlowInEasing))
                                )
                                .togetherWith(fadeOut(tween(180, easing = FastOutLinearInEasing)))
                        },
                        label = "MainDestinationTransition",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) { destination ->
                        when (destination) {
                            MainDestination.HISTORY -> HistoryRoute(
                                health = health,
                                onOpenUpdates = openUpdates,
                                // A "Near" feed with no synced position offers a
                                // sync, and the control that performs one lives on
                                // Settings — so the offer switches tabs rather than
                                // duplicating that control here.
                                onSyncLocation = { selected = MainDestination.SETTINGS },
                                showTopBar = false,
                                listState = historyListState,
                            )

                            MainDestination.SENSORS -> SensorsRoute(
                                health = health,
                                onOpenUpdates = openUpdates,
                                onAddSensor = onAddSensor,
                                // Same offer as the History feed makes: the
                                // control that syncs a position lives on
                                // Settings, so point at it rather than
                                // duplicating it here.
                                onSyncLocation = { selected = MainDestination.SETTINGS },
                                showTopBar = false,
                                listState = sensorsListState,
                            )

                            MainDestination.WARNING -> WarningRoute(
                                health = health,
                                onOpenUpdates = openUpdates,
                                showTopBar = false,
                                listState = warningListState,
                            )

                            MainDestination.CHAT -> ChatRoute(
                                health = health,
                                onOpenUpdates = openUpdates,
                                showTopBar = false,
                                listState = chatListState,
                            )

                            MainDestination.SETTINGS -> SettingsRoute(
                                health = health,
                                onOpenUpdates = openUpdates,
                                showTopBar = false,
                                scrollState = settingsScrollState,
                            )
                        }
                    }
                }

                // Outside AnimatedContent so a tab swap neither disposes a message that is
                // still up nor animates it with the screen underneath it.
                QuakeToastHost(
                    state = toastState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(innerPadding)
                        .padding(bottom = Dimens.ToastBottomGap),
                )
            }
        }
    }
}

/**
 * Custom flat, dark bottom navigation bar (Figma node 1:843). Each entry is a
 * 55×55 column pill containing a 24dp icon and a Nunito label. The active tab
 * uses a highlight fill with tinted icon/label, per the Figma design tokens.
 * Applies [navigationBarsPadding] so it clears the Android gesture bar.
 *
 * Only the *bottom* breathing-room padding is inside this composable's measured
 * box; the top margin is intentionally omitted so it is NOT folded into the
 * Scaffold's `innerPadding.bottom`. This keeps the content region's bottom edge
 * flush with the visible pill top, letting the History list own the gap via
 * [Dimens.CardListBottomPadding] as the single source of truth.
 */
@Composable
fun QuakeBottomNavigation(
    selected: MainDestination,
    onSelect: (MainDestination) -> Unit,
    modifier: Modifier = Modifier,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = Dimens.ScreenHorizontalPadding,
                end = Dimens.ScreenHorizontalPadding,
                bottom = Dimens.NavBarPaddingVertical,
            )
            .height(Dimens.NavBarHeight)
            .clip(RoundedCornerShape(Dimens.RadiusNavBar))
            .background(NavBarFill, RoundedCornerShape(Dimens.RadiusNavBar))
            .border(Dimens.BorderThin, NavBarBorder, RoundedCornerShape(Dimens.RadiusNavBar))
            .padding(horizontal = Dimens.NavBarPaddingHorizontal),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MainDestination.entries.forEach { destination ->
            NavItem(
                destination = destination,
                selected = destination == selected,
                label = destination.label(lang),
                onClick = { onSelect(destination) },
            )
        }
    }
}

/**
 * A single navigation entry: a 55×55 column pill with a 24dp icon above its
 * label. The container fill, icon tint and label colour highlight when active.
 *
 * The 55dp square already exceeds the 48dp minimum touch target, and the tap is a
 * plain [clickable] carrying the standard ripple (previously suppressed with
 * `indication = null`). [Role.Tab] plus [selected] let TalkBack announce the entry
 * as a tab and say which one is current, and the icon's `contentDescription` is
 * dropped because the label beneath it already names the destination — keeping it
 * would make TalkBack read every tab's name twice.
 */
@Composable
private fun NavItem(
    destination: MainDestination,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = destination.label,
) {
    // Captured under a distinct name: inside the semantics lambda a bare
    // `selected` would resolve to SemanticsPropertyReceiver.selected (whose getter
    // throws) rather than to this parameter.
    val isSelected = selected
    val containerColor = if (isSelected) NavActiveFill else Color.Transparent
    val contentColor = if (isSelected) NavActiveText else NavLabel

    Column(
        modifier = modifier
            .size(Dimens.NavItemSize)
            .clip(RoundedCornerShape(Dimens.RadiusNavItem))
            .background(containerColor, RoundedCornerShape(Dimens.RadiusNavItem))
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = isSelected },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Dimens.NavItemGap, Alignment.CenterVertically),
    ) {
        Image(
            painter = painterResource(id = destination.icon),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = ColorFilter.tint(if (isSelected) NavActiveText else TextPrimary),
            modifier = Modifier.size(Dimens.NavIconSize),
        )

        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun MainScreenPreview() {
    QuakeAlertTheme {
        MainScreen()
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun QuakeBottomNavigationPreview() {
    QuakeAlertTheme {
        QuakeBottomNavigation(
            selected = MainDestination.HISTORY,
            onSelect = {},
        )
    }
}

/**
 * Non-blocking update prompt shown above the bottom bar. Required updates
 * (`current < min_supported_version_code`) are non-dismissible; optional updates
 * (`current < latest_version_code` only) can be dismissed per version. Never gates alerts.
 */
@Composable
private fun UpdateBanner(
    update: AppUpdateInfo,
    lang: DisplayLanguage,
    onDownload: () -> Unit,
    onDismissOptional: () -> Unit,
) {
    if (update.isRequired) {
        val title = if (lang == DisplayLanguage.ID) {
            "Pembaruan kritis: v${update.latestVersionName}"
        } else {
            "Critical update: v${update.latestVersionName}"
        }
        BottomActionBanner(
            title = title,
            subtitle = update.releaseNotes,
            actionLabel = if (lang == DisplayLanguage.ID) "Unduh" else "Update",
            titleColor = MmiOrange,
            onAction = onDownload,
        )
    } else {
        val title = if (lang == DisplayLanguage.ID) {
            "Pembaruan tersedia: v${update.latestVersionName}"
        } else {
            "Update available: v${update.latestVersionName}"
        }
        BottomActionBanner(
            title = title,
            subtitle = update.releaseNotes,
            actionLabel = if (lang == DisplayLanguage.ID) "Unduh" else "Update",
            titleColor = TextPrimary,
            dismissLabel = if (lang == DisplayLanguage.ID) "Nanti" else "Later",
            onDismiss = onDismissOptional,
            onAction = onDownload,
        )
    }
}

/**
 * High-intensity universal warning banner when alerts are enabled but one or more
 * OS permissions/exemptions are missing. Non-dismissible; tapping Fix navigates
 * straight to Settings.
 */
@Composable
private fun ProtectionWarningBanner(
    missingPermissions: List<MissingPermission>,
    lang: DisplayLanguage,
    onFix: () -> Unit,
) {
    val (title, subtitle) = protectionBannerCopy(missingPermissions, lang)
    BottomActionBanner(
        title = title,
        subtitle = subtitle,
        actionLabel = if (lang == DisplayLanguage.ID) "Perbaiki" else "Fix",
        containerColor = MmiRedContainer,
        borderColor = MmiRed.copy(alpha = 0.75f),
        titleColor = TextPrimary,
        subtitleColor = TextPrimary.copy(alpha = 0.85f),
        iconRes = R.drawable.ic_alert_triangle,
        iconTint = MmiRed,
        actionColor = TextPrimary,
        onAction = onFix,
    )
}

@Composable
private fun LowVolumeBanner(
    lang: DisplayLanguage,
    onAdjust: () -> Unit,
    onDismiss: () -> Unit,
) {
    BottomActionBanner(
        title = if (lang == DisplayLanguage.ID) "Volume alarm rendah" else "Alarm volume is low",
        subtitle = if (lang == DisplayLanguage.ID) {
            "Naikkan volume agar sirene terdengar."
        } else {
            "Raise alarm volume so sirens stay audible."
        },
        actionLabel = if (lang == DisplayLanguage.ID) "Atur" else "Adjust",
        containerColor = ConnectingBadgeFill,
        borderColor = MmiOrange.copy(alpha = 0.75f),
        titleColor = TextPrimary,
        subtitleColor = TextPrimary.copy(alpha = 0.85f),
        iconRes = R.drawable.ic_alert_triangle,
        iconTint = MmiOrange,
        actionColor = TextPrimary,
        onAction = onAdjust,
        onDismiss = onDismiss,
    )
}

/**
 * Amber reminder banner shown when the user deliberately disabled Earthquake Alerts
 * in Settings, with one-tap re-enablement.
 */
@Composable
private fun AlertsDisabledBanner(
    lang: DisplayLanguage,
    onTurnOn: () -> Unit,
) {
    val title = if (lang == DisplayLanguage.ID) {
        "Peringatan gempa dimatikan"
    } else {
        "Earthquake alerts disabled"
    }
    val subtitle = if (lang == DisplayLanguage.ID) {
        "Alarm tidak akan berbunyi di perangkat ini"
    } else {
        "Warnings will not sound on this device"
    }
    BottomActionBanner(
        title = title,
        subtitle = subtitle,
        actionLabel = if (lang == DisplayLanguage.ID) "Nyalakan" else "Turn On",
        containerColor = ConnectingBadgeFill,
        borderColor = MmiOrange.copy(alpha = 0.65f),
        titleColor = MmiOrange,
        subtitleColor = TextSecondary,
        iconRes = R.drawable.ic_alert_triangle,
        iconTint = MmiOrange,
        actionColor = TextPrimary,
        onAction = onTurnOn,
    )
}

internal fun protectionBannerCopy(
    missingPermissions: List<MissingPermission>,
    lang: DisplayLanguage,
): Pair<String, String> {
    val primary = missingPermissions.firstOrNull()
    val lead = when (primary) {
        MissingPermission.NOTIFICATIONS ->
            if (lang == DisplayLanguage.ID) "Izin notifikasi diblokir" else "Notifications blocked"

        MissingPermission.FULLSCREEN_INTENTS ->
            if (lang == DisplayLanguage.ID) "Peringatan layar penuh mati" else "Full-screen alerts off"

        MissingPermission.BATTERY_OPTIMIZATION ->
            if (lang == DisplayLanguage.ID) "Optimasi baterai masih aktif" else "Battery optimisation active"

        MissingPermission.LOCATION ->
            if (lang == DisplayLanguage.ID) "Izin lokasi nonaktif" else "Location permission off"

        null ->
            if (lang == DisplayLanguage.ID) "Izin perlindungan belum lengkap" else "Protection permissions incomplete"
    }
    val extraCount = (missingPermissions.size - 1).coerceAtLeast(0)
    val title = if (extraCount > 0) {
        if (lang == DisplayLanguage.ID) "$lead (+$extraCount lainnya)" else "$lead (+$extraCount more)"
    } else {
        lead
    }
    val subtitle = if (lang == DisplayLanguage.ID) {
        "Perbaiki di Pengaturan agar peringatan gempa masuk"
    } else {
        "Fix in Settings so earthquake warnings work reliably"
    }
    return title to subtitle
}

@Composable
private fun BottomActionBanner(
    title: String,
    subtitle: String?,
    actionLabel: String,
    onAction: () -> Unit,
    containerColor: Color = CardSurface,
    borderColor: Color = CardBorder,
    titleColor: Color = MmiOrange,
    subtitleColor: Color = TextSecondary,
    @DrawableRes iconRes: Int? = null,
    iconTint: Color = titleColor,
    actionColor: Color = TextPrimary,
    dismissLabel: String? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(Dimens.SettingCardRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = Dimens.ScreenHorizontalPadding,
                end = Dimens.ScreenHorizontalPadding,
                bottom = Dimens.SettingCardTitleGap,
            )
            .clip(shape)
            .background(containerColor, shape)
            .border(Dimens.BorderThin, borderColor, shape)
            .padding(
                start = Dimens.SettingCardPaddingHorizontal,
                end = Dimens.SettingCardTitleGap,
                top = Dimens.SettingCardTitleGap,
                bottom = Dimens.SettingCardTitleGap,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.SettingCardTitleGap),
    ) {
        iconRes?.let { res ->
            Image(
                painter = painterResource(id = res),
                contentDescription = null,
                colorFilter = ColorFilter.tint(iconTint),
                modifier = Modifier.size(Dimens.NavIconSize),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = CardTitle,
                color = titleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let { text ->
                Text(
                    text = text,
                    style = CardSubtitle,
                    color = subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onDismiss != null && dismissLabel != null) {
                TextButton(onClick = onDismiss) {
                    Text(text = dismissLabel, style = ChipLabel, color = TextSecondary)
                }
            }
            TextButton(onClick = onAction) {
                Text(text = actionLabel, style = ChipLabel, color = actionColor)
            }
        }
    }
}
