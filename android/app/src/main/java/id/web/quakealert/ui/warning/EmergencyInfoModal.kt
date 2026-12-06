// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.EmergencyContacts
import id.web.quakealert.domain.EmergencyNumber
import id.web.quakealert.ui.common.ModalTabBar
import id.web.quakealert.ui.common.QuakeModalHeader
import id.web.quakealert.ui.common.QuakePageIndicator
import id.web.quakealert.ui.common.fadingEdges
import id.web.quakealert.ui.theme.BannerTitle
import id.web.quakealert.ui.theme.BorderLight
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.CardSubtitle
import id.web.quakealert.ui.theme.CardSurface
import id.web.quakealert.ui.theme.CardTitle
import id.web.quakealert.ui.theme.ChipLabel
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.FilterActiveFill
import id.web.quakealert.ui.theme.MicroCaption
import id.web.quakealert.ui.theme.PossibilityModalGradient
import id.web.quakealert.ui.theme.QuakeAlertTheme
import id.web.quakealert.ui.theme.SuccessGreen
import id.web.quakealert.ui.theme.SuccessGreenTranslucent
import id.web.quakealert.ui.theme.TextPrimary
import id.web.quakealert.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * "Emergency Steps & Contacts" as an overlay on the Warning screen, in its own
 * [Dialog] window. Every dismissal path — close button, back press, outside tap —
 * routes to [onDismiss], so it can never trap navigation during an alert.
 *
 * This replaces a button labelled "SHELTER & EMERGENCY INFO" whose handler was
 * empty. The label went with it: "shelter" promises evacuation points, which needs a
 * dataset the project does not have, and a button that promises one is worse than no
 * button. What is here instead is everything the app can answer honestly with no
 * network and no new backend — what to do in the next second, what to check once the
 * shaking stops, who to call where the phone actually is, and where the phone thinks
 * it is.
 *
 * @param info the resolved numbers and the position line, assembled by
 *   [WarningViewModel] when the overlay opens.
 * @param onDial invoked with a number to hand to the dialler.
 * @param onDismiss invoked by the close button, back press or an outside tap.
 */
@Composable
fun EmergencyInfoModalDialog(
    info: EmergencyInfoState,
    onDial: (String) -> Unit,
    onDismiss: () -> Unit,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        EmergencyInfoModal(
            info = info,
            onDial = onDial,
            onDismiss = onDismiss,
            lang = lang,
            modifier = Modifier.padding(Dimens.ScreenHorizontalPadding),
        )
    }
}

/**
 * Stateless card behind [EmergencyInfoModalDialog]. Exposed separately so it can be
 * previewed without a window.
 *
 * Section order is the order the information is needed in, not the order it is easiest
 * to read: the three shaking steps come first because they matter within the second
 * the overlay opens, and the numbers come before the coordinates because a dispatcher
 * has to be reached before a position can be read to them.
 */
@Composable
fun EmergencyInfoModal(
    info: EmergencyInfoState,
    onDial: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    val shape = RoundedCornerShape(Dimens.RadiusCard)
    val strings = emergencyStrings(lang)
    val pagerState = rememberPagerState(pageCount = { 2 })
    val scope = rememberCoroutineScope()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 620.dp)
            .clip(shape)
            .background(PossibilityModalGradient, shape)
            .border(Dimens.BorderThin, CardBorder, shape)
            .padding(Dimens.ModalPadding),
        verticalArrangement = Arrangement.spacedBy(Dimens.SettingCardContentGap),
    ) {
        QuakeModalHeader(onDismiss = onDismiss, title = strings.title, lang = lang)

        ModalTabBar(
            tabs = listOf(strings.tabDuring, strings.tabAfter),
            selectedIndex = pagerState.currentPage,
            onSelect = { index ->
                scope.launch { pagerState.animateScrollToPage(index) }
            },
        )

        HorizontalPager(
            state = pagerState,
            pageSpacing = Dimens.ModalPadding,
            beyondViewportPageCount = 1,
            verticalAlignment = Alignment.Top,
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .weight(1f, fill = false),
        ) { page ->
            if (page == 0) {
                val duringScroll = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fadingEdges(duringScroll)
                        .verticalScroll(duringScroll),
                    verticalArrangement = Arrangement.spacedBy(Dimens.SettingCardContentGap),
                ) {
                    EmergencyStep(
                        title = strings.dropTitle,
                        detail = strings.dropDetail,
                    )
                    EmergencyStep(
                        title = strings.coverTitle,
                        detail = strings.coverDetail,
                    )
                    EmergencyStep(
                        title = strings.holdTitle,
                        detail = strings.holdDetail,
                    )

                    HorizontalDivider(color = CardBorder)

                    SectionTitle(strings.contactsTitle)
                    EmergencyNumberGrid(
                        numbers = info.numbers,
                        onDial = onDial,
                        dialAction = strings.dialAction,
                    )
                    Text(text = strings.contactsNote, style = MicroCaption, color = TextSecondary)
                }
            } else {
                val afterScroll = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fadingEdges(afterScroll)
                        .verticalScroll(afterScroll),
                    verticalArrangement = Arrangement.spacedBy(Dimens.SettingCardContentGap),
                ) {
                    Text(text = strings.aftershocks, style = CardSubtitle, color = TextSecondary)
                    Text(text = strings.gas, style = CardSubtitle, color = TextSecondary)
                    Text(text = strings.exit, style = CardSubtitle, color = TextSecondary)
                    Text(text = strings.injuries, style = CardSubtitle, color = TextSecondary)

                    HorizontalDivider(color = CardBorder)

                    SectionTitle(strings.positionTitle)
                    if (info.coordinatesLabel != null) {
                        EmergencyCoordinatesCard(
                            coordinates = info.coordinatesLabel,
                            hint = strings.positionNote,
                            copyLabel = strings.copyAction,
                            copiedLabel = strings.copiedAction,
                        )
                    } else {
                        Text(text = strings.positionUnknown, style = CardSubtitle, color = TextSecondary)
                    }

                    Text(text = strings.offlineNote, style = MicroCaption, color = TextSecondary)
                }
            }
        }

        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            QuakePageIndicator(
                pageCount = 2,
                currentPage = pagerState.currentPage,
            )
        }
    }
}

/** Section heading inside the card, in the same weight as a card title. */
@Composable
private fun SectionTitle(text: String) {
    Text(text = text, style = CardTitle, color = TextPrimary)
}

/** One numbered shaking step: the instruction, then why it is the instruction. */
@Composable
private fun EmergencyStep(title: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.SettingCardTitleGap)) {
        Text(text = title, style = ChipLabel, color = TextPrimary)
        Text(text = detail, style = CardSubtitle, color = TextSecondary)
    }
}

/**
 * A tappable number row.
 *
 * The whole row is the target, and [minimumInteractiveComponentSize] guarantees the
 * 48dp minimum: this is a control aimed at someone whose hands are shaking, and a
 * digit-sized hit area is the wrong thing to hand them. It is announced as a button
 * with "Dial <number>" so a screen reader says what will happen rather than reading
 * two labels in a row.
 */

/**
 * Dial-pad style grid of emergency numbers. When the count is odd, the first
 * (universal 112) entry spans full width at the top so the remaining numbers
 * form balanced 2-column rows.
 */
@Composable
private fun EmergencyNumberGrid(
    numbers: List<EmergencyNumber>,
    onDial: (String) -> Unit,
    dialAction: (String) -> String,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val gridNumbers = if (numbers.size % 2 == 1 && numbers.isNotEmpty()) {
            EmergencyNumberTile(
                number = numbers.first(),
                onDial = onDial,
                dialAction = dialAction,
                prominent = true,
                modifier = Modifier.fillMaxWidth(),
            )
            numbers.drop(1)
        } else {
            numbers
        }

        gridNumbers.chunked(2).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                row.forEach { number ->
                    EmergencyNumberTile(
                        number = number,
                        onDial = onDial,
                        dialAction = dialAction,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun EmergencyNumberTile(
    number: EmergencyNumber,
    onDial: (String) -> Unit,
    dialAction: (String) -> String,
    modifier: Modifier = Modifier,
    prominent: Boolean = false,
) {
    val shape = RoundedCornerShape(Dimens.RadiusSmall)
    val action = dialAction(number.number)
    val borderColor = if (prominent) BorderLight else CardBorder

    Column(
        modifier = modifier
            .heightIn(min = 74.dp)
            .clip(shape)
            .background(CardSurface, shape)
            .border(Dimens.BorderThin, borderColor, shape)
            .clickable(role = Role.Button, onClickLabel = action) { onDial(number.number) }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Text(
            text = number.number,
            style = BannerTitle,
            color = TextPrimary,
            maxLines = 1,
        )
        Text(
            text = number.label,
            style = MicroCaption,
            color = TextSecondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun EmergencyCoordinatesCard(
    coordinates: String,
    hint: String,
    copyLabel: String,
    copiedLabel: String,
) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(Dimens.RadiusSmall)
    var copied by remember(coordinates) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2000L)
            copied = false
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CardSurface, shape)
            .border(Dimens.BorderThin, CardBorder, shape)
            .clickable(role = Role.Button, onClickLabel = copyLabel) {
                runCatching {
                    val clipboard =
                        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Coordinates", coordinates))
                    copied = true
                }
            }
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = coordinates, style = CardTitle, color = TextPrimary)
            Text(text = hint, style = MicroCaption, color = TextSecondary)
        }

        Box(
            modifier = Modifier
                .clip(shape)
                .background(if (copied) SuccessGreenTranslucent else FilterActiveFill, shape)
                .border(Dimens.BorderThin, if (copied) SuccessGreen else BorderLight, shape)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (copied) copiedLabel else copyLabel,
                style = ChipLabel,
                color = TextPrimary,
                maxLines = 1,
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun EmergencyInfoModalPreview() {
    QuakeAlertTheme {
        EmergencyInfoModal(
            info = EmergencyInfoState(
                numbers = EmergencyContacts.forCountry("ID"),
                coordinatesLabel = "-6.91750, 107.61910",
            ),
            onDial = {},
            onDismiss = {},
        )
    }
}
