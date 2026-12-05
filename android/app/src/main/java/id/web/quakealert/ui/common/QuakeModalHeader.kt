// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import id.web.quakealert.R
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.theme.AccentBlue
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.ChipLabel
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.ModalCloseFill
import id.web.quakealert.ui.theme.ModalTitle
import id.web.quakealert.ui.theme.TextPrimary
import id.web.quakealert.ui.theme.TextSecondary

/**
 * Shared overlay header (Figma nodes 123:1003 / 124:1201 / 124:1614): the [title]
 * optically centered across the full card width with the circular close button
 * pinned to the trailing edge.
 *
 * Figma balances the title against an empty 20dp spacer on the leading side, which
 * leaves it a few dp off-centre; centering against the container instead honours
 * the design's intent and stays symmetric at every width. Extracted so the About,
 * Earthquake Details and Earthquake Possibility overlays all share one source of
 * truth for the [Dimens.ModalCloseSize] chrome.
 *
 * Accessibility: the close disc is 44dp per Figma — just under the 48dp minimum —
 * so [minimumInteractiveComponentSize] pads its *touch* box out to 48dp while the
 * drawn disc keeps the design token exactly. It is applied outside the sizing and
 * background so no visual token is altered.
 *
 * @param onDismiss invoked by the close button.
 * @param title centered overlay header text.
 */
@Composable
fun QuakeModalHeader(
    onDismiss: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    lang: DisplayLanguage = DisplayLanguage.EN,
) {
    val closeShape = remember { RoundedCornerShape(Dimens.ModalCloseRadius) }

    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(text = title, style = ModalTitle)

        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .minimumInteractiveComponentSize()
                .size(Dimens.ModalCloseSize)
                .clip(closeShape)
                .background(ModalCloseFill, closeShape)
                .clickable(role = Role.Button, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(id = R.drawable.ic_close),
                contentDescription = if (lang == DisplayLanguage.ID) "Tutup" else "Close",
                tint = TextPrimary,
                modifier = Modifier.size(Dimens.ModalCloseIconSize),
            )
        }
    }
}

/**
 * Clean two-tab pill switcher shared by modal overlays that split urgent and
 * secondary information (e.g. Emergency Steps & Contacts, Activity & Protection).
 */
@Composable
fun ModalTabSwitcher(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val trackShape = remember { RoundedCornerShape(50) }
    val pillShape = remember { RoundedCornerShape(50) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(trackShape)
            .background(Color(0x14FFFFFF), trackShape)
            .border(Dimens.BorderThin, CardBorder, trackShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        tabs.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .minimumInteractiveComponentSize()
                    .clip(pillShape)
                    .background(if (selected) AccentBlue else Color.Transparent, pillShape)
                    .clickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = ChipLabel,
                    color = if (selected) TextPrimary else TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
