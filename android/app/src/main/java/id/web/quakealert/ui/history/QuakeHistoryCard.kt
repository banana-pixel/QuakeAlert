// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.web.quakealert.R
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.common.QuakePill
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.CardSubtitle
import id.web.quakealert.ui.theme.CardSurface
import id.web.quakealert.ui.theme.CardTitle
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.MmiOrange
import id.web.quakealert.ui.theme.MmiOrangeContainer
import id.web.quakealert.ui.theme.MmiRed
import id.web.quakealert.ui.theme.MmiRedContainer
import id.web.quakealert.ui.theme.NunitoFontFamily
import id.web.quakealert.ui.theme.ShareButtonFill
import id.web.quakealert.ui.theme.TextPrimary

/**
 * A single earthquake history entry (Figma node 1:715). Layout, left → right:
 *  1. Leading column: circular MMI intensity badge above a map thumbnail.
 *  2. Details column: location title, date/time metadata, distance badge + share.
 *  3. Trailing vertical accent bar acting as a "see more" affordance.
 *
 * The card is pinned to Figma's fixed 132dp height; the share button keeps its
 * compact 28x22dp box (no 48dp touch-target padding) so the row never outgrows
 * that height.
 */
@Composable
fun QuakeHistoryCard(
    item: QuakeHistoryItem,
    unitSystem: UnitSystem,
    onShareClicked: () -> Unit,
    onSeeMoreClicked: () -> Unit,
    modifier: Modifier = Modifier,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    val accent = if (item.severity == MmiSeverity.SEVERE) MmiRed else MmiOrange
    val badgeContainer =
        if (item.severity == MmiSeverity.SEVERE) MmiRedContainer else MmiOrangeContainer
    // Hoist the repeated card shape so clip/background/border share one instance
    // instead of allocating three identical shapes per (re)composition.
    val cardShape = remember { RoundedCornerShape(Dimens.RadiusCard) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(Dimens.CardHeight)
            .clip(cardShape)
            .background(CardSurface, cardShape)
            .border(Dimens.BorderThin, CardBorder, cardShape)
            .clickable(onClick = onSeeMoreClicked)
            .padding(
                start = Dimens.CardPaddingStart,
                top = Dimens.CardPaddingTop,
                end = Dimens.CardPaddingEnd,
                bottom = Dimens.CardPaddingBottom,
            ),
        horizontalArrangement = Arrangement.spacedBy(Dimens.CardContentGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LeadingColumn(intensity = item.intensity, accent = accent, container = badgeContainer)

        DetailsColumn(
            item = item,
            unitSystem = unitSystem,
            onShareClicked = onShareClicked,
            lang = lang,
            modifier = Modifier.weight(1f),
        )

        SeeMoreBar(accent = accent)
    }
}

/**
 * Circular MMI badge on the leading side of the card (Figma node 1:716).
 *
 * Held at [Dimens.CardLeadingColumnWidth] rather than sized to the badge, because
 * the detail overlay pins its own badge column to the same 45dp so the two start
 * their text on the same optical line.
 *
 * A grey square with a map glyph used to sit under the badge, standing in for a
 * per-row map thumbnail. It is gone: it drew a map that does not exist, and the two
 * honest ways to make it real are both wrong here — a `MapView` per row costs a GL
 * surface per row, and a raster snapshot costs a tile request per row on the screen
 * most likely to be opened with no network. The epicentre is on the overlay's map,
 * one tap away.
 */
@Composable
private fun LeadingColumn(
    intensity: String,
    accent: Color,
    container: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.width(Dimens.CardLeadingColumnWidth),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(Dimens.MmiBadgeSize)
                .clip(CircleShape)
                .background(container, CircleShape)
                .border(Dimens.MmiBadgeBorder, accent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = intensity,
                color = accent,
                fontFamily = NunitoFontFamily,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 15.sp,
            )
        }
    }
}

/** Location + timestamp metadata and the distance/share footer row. */
@Composable
private fun DetailsColumn(
    item: QuakeHistoryItem,
    unitSystem: UnitSystem,
    onShareClicked: () -> Unit,
    modifier: Modifier = Modifier,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    Column(
        modifier = modifier.fillMaxHeight(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Dimens.DetailTitleDistanceGap)) {
            // Shared CardTitle — identical base size/weight to the Sensor card's
            // "Station NODE-xxxx" header (single source of truth).
            Text(
                text = item.location,
                style = CardTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Shared CardSubtitle (dimmed) — matches the Sensor card's location line.
            Text(text = item.date, style = CardSubtitle)
            Text(text = item.time, style = CardSubtitle)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Dimens.DetailFooterGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Shared QuakePill capsule — same fill/stroke/shape as the Sensor
            // telemetry pills.
            QuakePill(
                text = item.distanceLabel(unitSystem, lang),
                modifier = Modifier.weight(1f),
            )
            ShareButton(onClick = onShareClicked, lang = lang)
        }
    }
}

/**
 * Compact share icon button (Figma node 1:728).
 *
 * Keeps a compact 36×24dp visual pill so the footer row stays symmetrical with
 * [QuakePill] and leaves enough width on small screens, while expanding the
 * interactive hit/accessibility target to 44×44dp without inflating the card.
 */
@Composable
private fun ShareButton(
    onClick: () -> Unit,
    lang: DisplayLanguage = DisplayLanguage.EN,
    modifier: Modifier = Modifier,
) {
    val shape = remember { RoundedCornerShape(Dimens.RadiusSmall) }
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .layout { measurable, _ ->
                val visualW = Dimens.ShareButtonWidth.roundToPx()
                val visualH = Dimens.ShareButtonHeight.roundToPx()
                val touchSize = Dimens.ShareButtonTouchTarget.roundToPx()
                val placeable = measurable.measure(Constraints.fixed(touchSize, touchSize))
                layout(visualW, visualH) {
                    placeable.placeRelative(
                        x = (visualW - touchSize) / 2,
                        y = (visualH - touchSize) / 2,
                    )
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(width = Dimens.ShareButtonWidth, height = Dimens.ShareButtonHeight)
                .clip(shape)
                .background(ShareButtonFill, shape)
                .indication(interactionSource, ripple()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_share),
                contentDescription = if (lang == DisplayLanguage.ID) {
                    "Bagikan detail gempa"
                } else {
                    "Share earthquake details"
                },
                tint = TextPrimary,
                modifier = Modifier.size(Dimens.ShareButtonIconSize),
            )
        }
    }
}

/**
 * Subtle right-hand vertical accent strip with a trailing arrow hinting at the
 * "see more" action (Figma node 1:733).
 *
 * Accessibility: the arrow is decorative — [contentDescription] is null because
 * the whole card is already the clickable, announced element for this action;
 * announcing the icon separately would duplicate it for TalkBack users.
 */
@Composable
private fun SeeMoreBar(accent: Color, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(Dimens.RadiusSmall)
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(Dimens.SeeMoreBarWidth)
            .clip(shape)
            .background(accent, shape)
            .border(Dimens.BorderThin, CardBorder, shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_arrow_right),
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(13.dp),
        )
    }
}
