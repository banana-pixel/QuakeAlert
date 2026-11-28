// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.sensors

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import id.web.quakealert.R

import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.common.QuakePill
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.CardSubtitle
import id.web.quakealert.ui.theme.CardSurface
import id.web.quakealert.ui.theme.CardTitle
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.MicroCaption
import id.web.quakealert.ui.theme.PillFill
import id.web.quakealert.ui.theme.SensorChipBorder
import id.web.quakealert.ui.theme.SensorChipFill
import id.web.quakealert.ui.theme.SensorNodeIdText
import id.web.quakealert.ui.theme.SensorSelectedFill
import id.web.quakealert.ui.theme.TextSecondary
import id.web.quakealert.ui.theme.StatusOfflineDot
import id.web.quakealert.ui.theme.StatusOfflineFill
import id.web.quakealert.ui.theme.StatusOnlineDot
import id.web.quakealert.ui.theme.StatusOnlineFill
import id.web.quakealert.ui.theme.TextPrimary


/**
 * A single sensor station entry (Figma node 1:1111). Layout, left → right:
 *  1. Leading chip column: a rounded cpu-chip badge above the "MPU 6050" label.
 *  2. Details column: station header ("Station" + accented NODE id), location,
 *     and two telemetry rows:
 *       Row 1: [• Online] [Last Ping : …]
 *       Row 2: [RSSI : …] [Latency : …]
 *
 * The station header and location reuse the shared [CardTitle] / [CardSubtitle]
 * typography, and every status/telemetry capsule is a shared [QuakePill], so
 * this card stays byte-consistent with the History card.
 *
 * All state and events are hoisted; tapping the card invokes [onClick].
 *
 * @param isSelected true for the row whose station the map is currently framing. Drawn
 *   as a [SensorNodeIdText] stroke over a lifted fill, both animated, so the tap has a
 *   visible answer on the list as well as on the map — without it the only feedback was
 *   a camera move at the top of the screen, which is easy to miss and impossible to
 *   attribute to a particular row. Announced through `semantics { selected }` as well,
 *   because a colour change alone tells a screen reader nothing.
 */
@Composable
fun SensorItemCard(
    item: SensorStationItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isSelected: Boolean = false,
    lang: DisplayLanguage = DisplayLanguage.EN,
    adminNodeBadge: String = "Admin Node"
) {
    val cardShape = remember { RoundedCornerShape(Dimens.RadiusCard) }
    val fill by animateColorAsState(
        targetValue = if (isSelected) SensorSelectedFill else CardSurface,
        animationSpec = tween(durationMillis = SELECTION_ANIMATION_MS),
        label = "SensorCardFill"
    )
    val stroke by animateColorAsState(
        targetValue = if (isSelected) SensorNodeIdText else CardBorder,
        animationSpec = tween(durationMillis = SELECTION_ANIMATION_MS),
        label = "SensorCardStroke"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(fill, cardShape)
            .border(
                width = if (isSelected) Dimens.BorderMedium else Dimens.BorderThin,
                color = stroke,
                shape = cardShape
            )
            .clickable(onClick = onClick)
            .semantics { selected = isSelected }
            .padding(
                start = Dimens.CardPaddingStart,
                top = Dimens.CardPaddingTop,
                end = Dimens.CardPaddingEnd,
                bottom = Dimens.CardPaddingBottom
            ),
        horizontalArrangement = Arrangement.spacedBy(Dimens.SensorCardContentGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ChipColumn(label = item.chipLabel)
        DetailsColumn(item = item, lang = lang, adminNodeBadge = adminNodeBadge, modifier = Modifier.weight(1f))
    }
}

/**
 * How long the selected card takes to pick up its highlight. Short enough to read as
 * the tap's own response rather than an animation of its own.
 */
private const val SELECTION_ANIMATION_MS = 200

/** cpu-chip badge stacked above the sensor-module label (Figma node 1:1112). */
@Composable
private fun ChipColumn(label: String, modifier: Modifier = Modifier) {
    val chipShape = RoundedCornerShape(Dimens.SensorChipRadius)
    Column(
        modifier = modifier.width(Dimens.SensorChipColumnWidth),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Dimens.SensorChipLabelGap)
    ) {
        Box(
            modifier = Modifier
                .size(Dimens.SensorChipBadgeSize)
                .clip(chipShape)
                .background(SensorChipFill, chipShape)
                .border(Dimens.BorderThin, SensorChipBorder, chipShape)
                .padding(Dimens.SensorChipIconPadding),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_cpu_chip),
                contentDescription = null,
                tint = TextPrimary,
                modifier = Modifier.size(Dimens.SensorChipIconSize)
            )
        }
        // "MPU 6050" — the card's smallest label. Figma ships 8sp; raised to the
        // app's 10sp legibility floor for micro-captions, which still fits the
        // SensorChipColumnWidth on one line.
        Text(
            text = label,
            style = MicroCaption,
            maxLines = 1,
            softWrap = false
        )
    }
}

// Status pill + header words in the card language (B2). Online/offline stay
// in English: that is what Indonesian tech users say.
private fun stationPrefixId(): String = "Stasiun "
private fun statusOnline(lang: DisplayLanguage): String =
    if (lang == DisplayLanguage.ID) "Online" else "Online"
private fun statusPending(lang: DisplayLanguage): String =
    if (lang == DisplayLanguage.ID) "Menunggu" else "Pending"
private fun statusOffline(lang: DisplayLanguage): String =
    if (lang == DisplayLanguage.ID) "Offline" else "Offline"

/** Station header, location and telemetry rows (Figma node 1:1118). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailsColumn(
    item: SensorStationItem,
    lang: DisplayLanguage = DisplayLanguage.EN,
    adminNodeBadge: String = "Admin Node",
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Dimens.SensorDetailsGap)
    ) {
        // Station header — "Station " (white) + accented cyan NODE id. Uses the
        // shared CardTitle so its base size/weight matches the History card's
        // location title exactly; only the NODE id span recolours.
        val stationText = buildAnnotatedString {
            append(if (lang == DisplayLanguage.ID) stationPrefixId() else "Station ")
            withStyle(SpanStyle(color = SensorNodeIdText)) {
                append(item.stationId)
            }
        }
        Text(
            text = stationText,
            style = CardTitle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Location subtitle — shared dimmed CardSubtitle, matching the History
        // card's date/time metadata styling.
        Text(
            text = item.location,
            style = CardSubtitle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Row 1: status pill + Last Ping, wrapping cleanly when Admin Node badge is present.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Dimens.SensorChipRowGap),
            verticalArrangement = Arrangement.spacedBy(Dimens.SensorDetailsGap)
        ) {
            val (label, fill, dot) = when (item.status) {
                SensorStatus.ONLINE -> Triple(statusOnline(lang), StatusOnlineFill, StatusOnlineDot)
                // Pending is trust, not health: the neutral pill (same fill as the
                // telemetry pills) says "not yet vouched for" without borrowing the
                // alarm of Offline red for a node that may be perfectly healthy.
                SensorStatus.PENDING -> Triple(statusPending(lang), PillFill, TextSecondary)
                SensorStatus.OFFLINE -> Triple(statusOffline(lang), StatusOfflineFill, StatusOfflineDot)
            }
            QuakePill(text = label, fill = fill, dotColor = dot)
            // Operator designation (D-036): beside status and ping, never in
            // place of them — it says who the operator trusts, not how the
            // node is doing.
            if (item.isAdminNode) {
                QuakePill(text = adminNodeBadge)
            }
            QuakePill(text = item.telemetry.lastPing)
        }

        // Row 2: RSSI + Latency, wrapping cleanly on narrow screens / large font scales.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Dimens.SensorChipRowGap),
            verticalArrangement = Arrangement.spacedBy(Dimens.SensorDetailsGap)
        ) {
            QuakePill(text = item.telemetry.rssi)
            QuakePill(text = item.telemetry.latency)
        }
    }
}
