// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.common

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.pullToRefreshIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import id.web.quakealert.R
import id.web.quakealert.ui.theme.CardBorder
import id.web.quakealert.ui.theme.CardSurface
import id.web.quakealert.ui.theme.Dimens

/**
 * Shortest time the pull-to-refresh indicator stays on screen, in milliseconds.
 *
 * Not cosmetic. `PullToRefreshBox` parks its indicator at the threshold the moment
 * the finger lifts and retracts it *only* when the `isRefreshing` flag it was given
 * goes true → false — `PullToRefreshElement.update` calls the node's `update()` only
 * when the value actually changed. Compose reads state once per frame, so a refresh
 * that begins and ends inside a single frame is invisible to it: the flag was false
 * before and false after, nothing changed, and the spinner is left parked with no
 * further transition coming to retract it.
 *
 * That is not a rare case. A pull with no network fails in a millisecond or two, and
 * the "Near with no fix" path answers without a request at all.
 *
 * A floor on how long the flag stays true makes the transition span at least one
 * frame in every case, which is also why the value is far above a frame: it doubles
 * as the usual anti-flicker floor, so a fast answer reads as a refresh that happened
 * rather than a twitch.
 */
internal const val MIN_REFRESH_VISIBLE_MS: Long = 400L

/**
 * How much longer the refresh flag must stay set, given how long it has been set
 * already. Zero once the request has outlived the floor, which is the common case.
 *
 * Clamped at both ends: never negative, and never longer than the floor itself, so
 * an elapsed time that reads as negative — a wrong clock, or a hold asked about
 * before the indicator was ever raised — cannot turn a floor into a long wait.
 *
 * @param elapsedMs time since the indicator was shown.
 * @param minimumMs the floor, defaulting to [MIN_REFRESH_VISIBLE_MS].
 */
internal fun remainingRefreshHoldMs(
    elapsedMs: Long,
    minimumMs: Long = MIN_REFRESH_VISIBLE_MS,
): Long = (minimumMs - elapsedMs).coerceIn(0L, minimumMs)

/**
 * Branded pull-to-refresh indicator showing the QuakeAlert logo: scales and
 * rotates gently with the pull distance, then pulses smoothly while refreshing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuakePullToRefreshIndicator(
    state: PullToRefreshState,
    isRefreshing: Boolean,
    modifier: Modifier = Modifier,
) {
    val pulseScale = if (isRefreshing) {
        val transition = rememberInfiniteTransition(label = "QuakeRefreshPulse")
        val animated by transition.animateFloat(
            initialValue = 0.92f,
            targetValue = 1.08f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 650, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "QuakeRefreshScale",
        )
        animated
    } else {
        1f
    }

    Box(
        modifier = modifier
            .pullToRefreshIndicator(
                state = state,
                isRefreshing = isRefreshing,
                containerColor = CardSurface,
                threshold = PullToRefreshDefaults.PositionalThreshold,
            )
            .size(40.dp)
            .background(CardSurface, CircleShape)
            .border(Dimens.BorderThin, CardBorder, CircleShape)
            .padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_quake_logo),
            contentDescription = null,
            modifier = Modifier.graphicsLayer {
                val fraction = state.distanceFraction.coerceIn(0f, 1.2f)
                val pullScale = if (isRefreshing) 1f else (0.6f + 0.4f * fraction.coerceAtMost(1f))
                scaleX = pullScale * pulseScale
                scaleY = pullScale * pulseScale
                rotationZ = if (isRefreshing) 0f else fraction * 35f
                alpha = if (isRefreshing) 1f else fraction.coerceIn(0f, 1f)
            },
        )
    }
}
