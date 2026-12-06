// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import id.web.quakealert.R
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.common.EventDetailPulseOverlay
import id.web.quakealert.ui.common.LocalQuakeToast
import id.web.quakealert.ui.common.MapAttribution
import id.web.quakealert.ui.common.MapFocus
import id.web.quakealert.ui.common.MmiBadgeColumn
import id.web.quakealert.ui.common.QuakeToastState
import id.web.quakealert.ui.common.SeismicMetricsRow
import id.web.quakealert.ui.common.severityAccent
import id.web.quakealert.ui.common.severityBadgeContainer
import id.web.quakealert.ui.common.severityModalGradient
import id.web.quakealert.ui.common.snapshotBasemap
import id.web.quakealert.ui.theme.CardSubtitle
import id.web.quakealert.ui.theme.ChipLabel
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.EventDetailDividerColor
import id.web.quakealert.ui.theme.EventDetailLocation
import id.web.quakealert.ui.theme.EventDetailMeta
import id.web.quakealert.ui.theme.MapSurfaceFallback
import id.web.quakealert.ui.theme.MicroCaption
import id.web.quakealert.ui.theme.ModalTitle
import id.web.quakealert.ui.theme.QuakeAlertTheme
import id.web.quakealert.ui.theme.TextPrimary
import id.web.quakealert.ui.theme.TextSecondary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream

private const val SHARE_CARD_WIDTH_DP = 360
private const val SHARE_CARD_HEIGHT_DP = 450
private const val SHARE_CARD_PIXEL_RATIO = 3f
private const val SHARE_CARD_WIDTH_PX = 1080
private const val SHARE_CARD_HEIGHT_PX = 1350
private const val SHARE_MAP_WIDTH_DP = 324
private const val SHARE_MAP_HEIGHT_DP = 176
private const val SHARE_CACHE_DIR = "shared_events"
private const val SHARE_CACHE_TTL_MS = 60L * 60L * 1000L

internal data class PendingShare(
    val item: QuakeHistoryItem,
    val mapBitmap: Bitmap?,
)

@Stable
class QuakeEventShareState internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    internal val lang: DisplayLanguage,
    private val chooserTitle: String,
    private val toastState: QuakeToastState,
) {
    internal var pending by mutableStateOf<PendingShare?>(null)
        private set
    private var isPreparing by mutableStateOf(false)

    fun share(item: QuakeHistoryItem) {
        if (isPreparing || pending != null) return
        isPreparing = true
        toastState.show(
            if (lang == DisplayLanguage.ID) "Menyiapkan gambar..." else "Preparing image...",
        )
        scope.launch {
            try {
                val mapBitmap = snapshotBasemap(
                    context = context,
                    focus = MapFocus(
                        latitude = item.latitude,
                        longitude = item.longitude,
                        zoom = MapFocus.ZOOM_EVENT,
                    ),
                    widthDp = SHARE_MAP_WIDTH_DP,
                    heightDp = SHARE_MAP_HEIGHT_DP,
                    pixelRatio = SHARE_CARD_PIXEL_RATIO,
                )
                pending = PendingShare(item = item, mapBitmap = mapBitmap)
            } catch (t: Throwable) {
                isPreparing = false
                throw t
            }
        }
    }

    internal fun clearPending() {
        pending = null
        isPreparing = false
    }

    internal fun launchShareChooser(item: QuakeHistoryItem, imageUri: android.net.Uri?) {
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                putExtra(Intent.EXTRA_SUBJECT, "QuakeAlert: ${item.location}")
                putExtra(Intent.EXTRA_TEXT, item.toShareText(lang = lang))
                if (imageUri != null) {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, imageUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else {
                    type = "text/plain"
                }
            }
            context.startActivity(Intent.createChooser(send, chooserTitle))
        }
    }
}

@Composable
fun rememberQuakeEventShareState(
    lang: DisplayLanguage,
    chooserTitle: String,
): QuakeEventShareState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toastState = LocalQuakeToast.current
    return remember(context, scope, lang, chooserTitle, toastState) {
        QuakeEventShareState(
            context = context,
            scope = scope,
            lang = lang,
            chooserTitle = chooserTitle,
            toastState = toastState,
        )
    }
}

/**
 * Off-screen Compose host that records [QuakeShareCard] into a 1080x1080 PNG
 * whenever [state] has a pending share, then opens the system share sheet.
 */
@Composable
fun QuakeShareCardHost(
    state: QuakeEventShareState,
    modifier: Modifier = Modifier,
) {
    val pending = state.pending ?: return
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val fallbackFontResolver = LocalFontFamilyResolver.current
    val fixedFontFamilyResolver = remember(context, configuration, fallbackFontResolver) {
        runCatching {
            val fixedConfig = Configuration(configuration).apply {
                fontScale = 1f
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    fontWeightAdjustment = 0
                }
            }
            createFontFamilyResolver(context.createConfigurationContext(fixedConfig))
        }.getOrDefault(fallbackFontResolver)
    }
    val graphicsLayer = rememberGraphicsLayer()

    Box(
        modifier = modifier.layout { measurable, _ ->
            val placeable = measurable.measure(
                Constraints.fixed(SHARE_CARD_WIDTH_PX, SHARE_CARD_HEIGHT_PX),
            )
            layout(1, 1) {
                placeable.place(0, 0)
            }
        },
    ) {
        CompositionLocalProvider(
            LocalDensity provides Density(SHARE_CARD_PIXEL_RATIO, fontScale = 1f),
            LocalLayoutDirection provides LayoutDirection.Ltr,
            LocalFontFamilyResolver provides fixedFontFamilyResolver,
        ) {
            QuakeAlertTheme {
                Box(
                    modifier = Modifier
                        .requiredSize(
                            width = SHARE_CARD_WIDTH_DP.dp,
                            height = SHARE_CARD_HEIGHT_DP.dp,
                        )
                        .drawWithContent {
                            graphicsLayer.record(
                                size = IntSize(SHARE_CARD_WIDTH_PX, SHARE_CARD_HEIGHT_PX),
                            ) {
                                this@drawWithContent.drawContent()
                            }
                        },
                ) {
                    QuakeShareCard(
                        event = pending.item,
                        lang = state.lang,
                        mapBitmap = pending.mapBitmap,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    LaunchedEffect(pending) {
        try {
            withFrameNanos { }
            withFrameNanos { }
            val imageUri = withTimeoutOrNull(3000L) {
                graphicsLayer.toImageBitmap().asAndroidBitmap()
            }?.let { captured ->
                withContext(Dispatchers.IO) {
                    runCatching {
                        val software = if (captured.config == Bitmap.Config.HARDWARE) {
                            captured.copy(Bitmap.Config.ARGB_8888, false)
                        } else {
                            captured
                        }
                        try {
                            writeSharePng(context, pending.item.id, software)
                        } finally {
                            if (software !== captured) {
                                software.recycle()
                            }
                            captured.recycle()
                        }
                    }.getOrNull()
                }
            }
            state.launchShareChooser(pending.item, imageUri)
        } finally {
            state.clearPending()
        }
    }
}

private fun writeSharePng(
    context: Context,
    eventId: String,
    bitmap: Bitmap,
) = run {
    val dir = File(context.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
    val cutoff = System.currentTimeMillis() - SHARE_CACHE_TTL_MS
    dir.listFiles()?.forEach { file ->
        if (file.lastModified() < cutoff) {
            file.delete()
        }
    }
    val safeId = eventId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "event" }
    val file = File(dir, "quake_${safeId}_${System.currentTimeMillis()}.png")
    FileOutputStream(file).use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    }
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
}

/**
 * 1:1 (1080x1080 at 3x density) Compose Share Card reusing QuakeAlert's native
 * [MmiBadgeColumn], [EventDetailPulseOverlay], [SeismicMetricsRow], and
 * [MapAttribution] so every badge, label, and epicentre marker matches the app.
 */
@Composable
fun QuakeShareCard(
    event: QuakeHistoryItem,
    lang: DisplayLanguage,
    mapBitmap: Bitmap?,
    modifier: Modifier = Modifier,
) {
    val accent = severityAccent(event.severity)
    val badgeContainer = severityBadgeContainer(event.severity)
    val gradient = severityModalGradient(event.severity)
    val impactDescription = remember(event.intensity, lang) {
        mmiImpactDescription(event.intensity, lang)
    }
    val title = if (lang == DisplayLanguage.ID) "INFO GEMPA" else "EARTHQUAKE REPORT"
    val footerSubtitle = if (lang == DisplayLanguage.ID) {
        "Dari aplikasi QuakeAlert \u00b7 Unduh gratis di quakealert.web.id"
    } else {
        "From the QuakeAlert app \u00b7 Download free at quakealert.web.id"
    }
    val mapShape = remember { RoundedCornerShape(Dimens.RadiusCard) }

    Column(
        modifier = modifier
            .background(gradient)
            .padding(Dimens.ModalPadding),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = ModalTitle,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(accent.copy(alpha = 0.65f)),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Dimens.EventDetailSectionGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MmiBadgeColumn(
                intensity = event.intensity,
                accent = accent,
                container = badgeContainer,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = event.location,
                    style = EventDetailLocation,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = event.timestampLabel,
                    style = EventDetailMeta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (impactDescription != null) {
                    Text(
                        text = impactDescription,
                        style = CardSubtitle,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(mapShape)
                .background(MapSurfaceFallback),
        ) {
            if (mapBitmap != null) {
                Image(
                    bitmap = mapBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                MapAttribution(modifier = Modifier.align(Alignment.BottomStart))
            }
            EventDetailPulseOverlay(
                accent = accent,
                modifier = Modifier.fillMaxSize(),
            )
        }

        SeismicMetricsRow(event = event, lang = lang)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimens.BorderThin)
                .background(EventDetailDividerColor),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_quake_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(6.dp)),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "QuakeAlert",
                    style = ChipLabel,
                    color = TextPrimary,
                    maxLines = 1,
                )
                Text(
                    text = footerSubtitle,
                    style = MicroCaption,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Preview(widthDp = SHARE_CARD_WIDTH_DP, heightDp = SHARE_CARD_HEIGHT_DP)
@Composable
private fun QuakeShareCardPreview() {
    QuakeAlertTheme {
        QuakeShareCard(
            event = QuakeHistoryItem(
                id = "preview-1",
                intensity = "V",
                severity = MmiSeverity.MODERATE,
                location = "Bandung, West Java, ID",
                date = "05 Dec 2026",
                time = "10:15:00 WIB",
                distanceKm = 18,
                relativeTime = "2 mins ago",
                pgaLabel = "42.5 gal",
                reportingNodesLabel = "5 sensors",
                coordinates = "-6.91750, 107.61910",
                latitude = -6.9175,
                longitude = 107.6191,
            ),
            lang = DisplayLanguage.ID,
            mapBitmap = null,
            modifier = Modifier.fillMaxSize(),
        )
    }
}
