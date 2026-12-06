// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import id.web.quakealert.R
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.theme.ChipLabel
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.ModalCloseFill
import id.web.quakealert.ui.theme.ModalTitle
import id.web.quakealert.ui.theme.NavActiveFill
import id.web.quakealert.ui.theme.NavActiveText
import id.web.quakealert.ui.theme.NavBarBorder
import id.web.quakealert.ui.theme.NavBarFill
import id.web.quakealert.ui.theme.NavLabel
import id.web.quakealert.ui.theme.TextPrimary
import id.web.quakealert.ui.theme.TextSecondary

/**
 * Shared overlay header (Figma nodes 123:1003 / 124:1201 / 124:1614): the [title]
 * optically centered across the full card width with the circular close button
 * pinned to the trailing edge.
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
 * Top-anchored two-tab bar for modal overlays, styled after QuakeAlert's
 * bottom navigation bar ([NavBarFill], [NavBarBorder], [NavActiveFill]) with
 * concentric 16dp/12dp corners so the active pill fills its slot cleanly.
 */
@Composable
fun ModalTabBar(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val outerShape = remember { RoundedCornerShape(Dimens.RadiusNavItem) }
    val innerShape = remember { RoundedCornerShape(12.dp) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(outerShape)
            .background(NavBarFill, outerShape)
            .border(Dimens.BorderThin, NavBarBorder, outerShape)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { index, label ->
            val isSelected = index == selectedIndex
            val fill by animateColorAsState(
                targetValue = if (isSelected) NavActiveFill else Color.Transparent,
                label = "ModalTabFill",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(innerShape)
                    .background(fill, innerShape)
                    .clickable(role = Role.Tab) { onSelect(index) }
                    .semantics { selected = isSelected },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = ChipLabel,
                    color = if (isSelected) TextPrimary else NavLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Subtle animated pill/dot indicator at the bottom of swipeable modal pagers.
 */
@Composable
fun ModalPagerIndicator(
    pageCount: Int,
    currentPage: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(pageCount) { index ->
            val active = index == currentPage
            val width by animateDpAsState(
                targetValue = if (active) 18.dp else 6.dp,
                label = "ModalPagerIndicatorWidth",
            )
            val color by animateColorAsState(
                targetValue = if (active) NavActiveText else TextSecondary.copy(alpha = 0.35f),
                label = "ModalPagerIndicatorColor",
            )
            Box(
                modifier = Modifier
                    .size(width = width, height = 6.dp)
                    .clip(CircleShape)
                    .background(color, CircleShape),
            )
        }
    }
}
