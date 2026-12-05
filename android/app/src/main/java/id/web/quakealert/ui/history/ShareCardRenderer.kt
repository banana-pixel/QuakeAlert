package id.web.quakealert.ui.history

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import id.web.quakealert.R
import id.web.quakealert.domain.DisplayLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

private const val CARD_SIZE_PX = 1080
private const val MAP_ZOOM = 10
private const val TILE_SIZE_PX = 256
private const val SHARE_CACHE_DIR = "shared_events"
private const val SHARE_CACHE_TTL_MS = 60L * 60L * 1000L

private val shareTileClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(2500L, TimeUnit.MILLISECONDS)
        .readTimeout(2500L, TimeUnit.MILLISECONDS)
        .callTimeout(2500L, TimeUnit.MILLISECONDS)
        .build()
}

suspend fun shareQuakeEvent(
    context: Context,
    item: QuakeHistoryItem,
    lang: DisplayLanguage,
    chooserTitle: String,
) {
    val shareText = item.toShareText(lang = lang)
    val imageUri = withContext(Dispatchers.IO) {
        runCatching {
            val mapTiles = fetchCartoDarkTileGrid(item.latitude, item.longitude)
            val bitmap = renderShareCardBitmap(context, item, lang, mapTiles)
            try {
                writeSharePng(context, item.id, bitmap)
            } finally {
                bitmap.recycle()
                mapTiles?.values?.forEach { it.recycle() }
            }
        }.getOrNull()
    }

    runCatching {
        val send = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_SUBJECT, "QuakeAlert: ${item.location}")
            putExtra(Intent.EXTRA_TEXT, shareText)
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

private fun writeSharePng(context: Context, eventId: String, bitmap: Bitmap) = run {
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

private fun fetchCartoDarkTileGrid(lat: Double, lon: Double): Map<Pair<Int, Int>, Bitmap>? {
    if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) return null
    val n = 1 shl MAP_ZOOM
    val (xTileExact, yTileExact) = latLonToTileFraction(lat, lon, MAP_ZOOM)
    val centerX = floor(xTileExact).toInt()
    val centerY = floor(yTileExact).toInt()
    val tiles = mutableMapOf<Pair<Int, Int>, Bitmap>()

    for (dy in -1..1) {
        val ty = centerY + dy
        if (ty !in 0 until n) continue
        for (dx in -1..1) {
            val tx = ((centerX + dx) % n + n) % n
            val url = "https://basemaps.cartocdn.com/dark_all/$MAP_ZOOM/$tx/$ty.png"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "QuakeAlert-Android/1.0")
                .build()
            val bmp = runCatching {
                shareTileClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val bytes = response.body?.bytes() ?: return@use null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.getOrNull()
            if (bmp != null) {
                tiles[dx to dy] = bmp
            }
        }
    }
    return tiles.takeIf { it.isNotEmpty() }
}

private fun latLonToTileFraction(lat: Double, lon: Double, zoom: Int): Pair<Double, Double> {
    val clampedLat = lat.coerceIn(-85.05112878, 85.05112878)
    val latRad = clampedLat * PI / 180.0
    val n = (1 shl zoom).toDouble()
    val x = (lon + 180.0) / 360.0 * n
    val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    return x to y
}

private fun renderShareCardBitmap(
    context: Context,
    item: QuakeHistoryItem,
    lang: DisplayLanguage,
    mapTiles: Map<Pair<Int, Int>, Bitmap>?,
): Bitmap {
    val bitmap = Bitmap.createBitmap(CARD_SIZE_PX, CARD_SIZE_PX, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    // 1. Background gradient
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f,
            0f,
            0f,
            CARD_SIZE_PX.toFloat(),
            0xFF00182A.toInt(),
            0xFF000000.toInt(),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, CARD_SIZE_PX.toFloat(), CARD_SIZE_PX.toFloat(), bgPaint)

    val pad = 56f
    val contentWidth = CARD_SIZE_PX - pad * 2f

    // 2. Header: App icon + QuakeAlert + Alert badge
    drawHeader(context, canvas, item, lang, pad, contentWidth)

    // 3. MMI Hero Row (badge + severity + impact description)
    val heroTop = 148f
    val heroBottom = drawMmiHero(canvas, item, lang, pad, heroTop, contentWidth)

    // 4. Location & Timestamp
    val locPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val locTop = heroBottom + 24f
    val locLayout = StaticLayout.Builder
        .obtain(item.location, 0, item.location.length, locPaint, contentWidth.toInt())
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setMaxLines(2)
        .build()
    canvas.save()
    canvas.translate(pad, locTop)
    locLayout.draw(canvas)
    canvas.restore()

    val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9EB3C2.toInt()
        textSize = 26f
        typeface = Typeface.DEFAULT
    }
    val timeY = locTop + locLayout.height + 30f
    canvas.drawText(item.timestampLabel, pad, timeY, timePaint)

    // 5. Map Card (Carto dark tiles + offline dark-grid fallback)
    val mapTop = timeY + 26f
    val metricsHeight = 146f
    val footerReserve = 78f
    val mapBottom = CARD_SIZE_PX - pad - footerReserve - metricsHeight - 22f
    val mapRect = RectF(pad, mapTop, pad + contentWidth, mapBottom)
    drawMapPanel(canvas, item, mapRect, mapTiles)

    // 6. Two Public Metric Cards (PGA + Reporting Nodes — never private distance)
    val metricsTop = mapBottom + 22f
    val gap = 20f
    val cardW = (contentWidth - gap) / 2f
    val pgaTitle = if (lang == DisplayLanguage.ID) "PERCEPATAN TANAH" else "PEAK GROUND ACCEL."
    val nodesTitle = if (lang == DisplayLanguage.ID) "SENSOR PELAPOR" else "REPORTING SENSORS"
    drawMetricCard(canvas, RectF(pad, metricsTop, pad + cardW, metricsTop + metricsHeight), pgaTitle, item.pgaLabel)
    drawMetricCard(
        canvas,
        RectF(pad + cardW + gap, metricsTop, pad + contentWidth, metricsTop + metricsHeight),
        nodesTitle,
        item.reportingNodesLabel,
    )

    // 7. Footer
    val footerY = CARD_SIZE_PX - pad + 4f
    val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7D93A5.toInt()
        textSize = 24f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    canvas.drawText("quakealert.web.id", pad, footerY, footerPaint)

    val coordsText = String.format(java.util.Locale.US, "%.3f, %.3f", item.latitude, item.longitude)
    val coordsWidth = footerPaint.measureText(coordsText)
    canvas.drawText(coordsText, pad + contentWidth - coordsWidth, footerY, footerPaint)

    return bitmap
}

private fun drawHeader(
    context: Context,
    canvas: Canvas,
    item: QuakeHistoryItem,
    lang: DisplayLanguage,
    pad: Float,
    contentWidth: Float,
) {
    val iconSize = 56
    val iconDrawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher_round)
    iconDrawable?.setBounds(pad.toInt(), pad.toInt(), pad.toInt() + iconSize, pad.toInt() + iconSize)
    iconDrawable?.draw(canvas)

    val brandPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    canvas.drawText("QuakeAlert", pad + iconSize + 18f, pad + 39f, brandPaint)

    val badgeText = if (lang == DisplayLanguage.ID) "INFO GEMPA" else "QUAKE REPORT"
    val accent = severityAccentColor(item.severity)
    val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        textSize = 22f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val textW = badgePaint.measureText(badgeText)
    val pillW = textW + 36f
    val pillH = 44f
    val pillLeft = pad + contentWidth - pillW
    val pillTop = pad + 6f
    val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
    val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = severityContainerColor(item.severity)
    }
    val pillBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = accent
    }
    canvas.drawRoundRect(pillRect, 22f, 22f, pillBg)
    canvas.drawRoundRect(pillRect, 22f, 22f, pillBorder)
    canvas.drawText(badgeText, pillLeft + 18f, pillTop + 30f, badgePaint)
}

private fun drawMmiHero(
    canvas: Canvas,
    item: QuakeHistoryItem,
    lang: DisplayLanguage,
    pad: Float,
    top: Float,
    contentWidth: Float,
): Float {
    val accent = severityAccentColor(item.severity)
    val container = severityContainerColor(item.severity)
    val badgeSize = 116f
    val badgeRect = RectF(pad, top, pad + badgeSize, top + badgeSize)

    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = container }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = accent
    }
    canvas.drawRoundRect(badgeRect, 24f, 24f, bgPaint)
    canvas.drawRoundRect(badgeRect, 24f, 24f, borderPaint)

    val mmiNumPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        textSize = 52f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText(item.intensity, badgeRect.centerX(), top + 64f, mmiNumPaint)

    val mmiLabelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCFD8DC.toInt()
        textSize = 20f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    canvas.drawText("MMI", badgeRect.centerX(), top + 96f, mmiLabelPaint)

    val textLeft = pad + badgeSize + 24f
    val textWidth = (contentWidth - badgeSize - 24f).toInt().coerceAtLeast(100)
    val sevPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        textSize = 30f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    canvas.drawText(item.severity.label(lang).uppercase(), textLeft, top + 34f, sevPaint)

    val impact = mmiImpactDescription(item.intensity, lang).orEmpty()
    if (impact.isNotEmpty()) {
        val impactPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD9E4EC.toInt()
            textSize = 25f
            typeface = Typeface.DEFAULT
        }
        val impactLayout = StaticLayout.Builder
            .obtain(impact, 0, impact.length, impactPaint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(2)
            .build()
        canvas.save()
        canvas.translate(textLeft, top + 48f)
        impactLayout.draw(canvas)
        canvas.restore()
        return maxOf(top + badgeSize, top + 48f + impactLayout.height)
    }

    return top + badgeSize
}

private fun drawMapPanel(
    canvas: Canvas,
    item: QuakeHistoryItem,
    rect: RectF,
    mapTiles: Map<Pair<Int, Int>, Bitmap>?,
) {
    val clipPath = Path().apply {
        addRoundRect(rect, 28f, 28f, Path.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(clipPath)

    // Base dark map background (also serves as offline fallback)
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0F1924.toInt() }
    canvas.drawRect(rect, bgPaint)

    if (mapTiles != null && mapTiles.isNotEmpty()) {
        val (xExact, yExact) = latLonToTileFraction(item.latitude, item.longitude, MAP_ZOOM)
        val centerTileX = floor(xExact)
        val centerTileY = floor(yExact)
        val fracX = (xExact - centerTileX).toFloat()
        val fracY = (yExact - centerTileY).toFloat()

        // Scale tiles slightly so the 3x3 grid comfortably covers the map rectangle
        val tileDrawSize = maxOf(rect.width(), rect.height()) * 0.65f
        val originLeft = rect.centerX() - fracX * tileDrawSize
        val originTop = rect.centerY() - fracY * tileDrawSize

        val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        for ((key, bmp) in mapTiles) {
            val (dx, dy) = key
            val left = originLeft + dx * tileDrawSize
            val top = originTop + dy * tileDrawSize
            val dst = RectF(left, top, left + tileDrawSize, top + tileDrawSize)
            canvas.drawBitmap(bmp, null, dst, tilePaint)
        }
    } else {
        // Offline dark-grid fallback
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1B2C3D.toInt()
            strokeWidth = 2f
        }
        val step = 48f
        var x = rect.left + step
        while (x < rect.right) {
            canvas.drawLine(x, rect.top, x, rect.bottom, gridPaint)
            x += step
        }
        var y = rect.top + step
        while (y < rect.bottom) {
            canvas.drawLine(rect.left, y, rect.right, y, gridPaint)
            y += step
        }
    }

    // Epicenter rings & pin
    val accent = severityAccentColor(item.severity)
    val cx = rect.centerX()
    val cy = rect.centerY()
    val outerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(45, Color.red(accent), Color.green(accent), Color.blue(accent))
    }
    val innerRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, Color.red(accent), Color.green(accent), Color.blue(accent))
    }
    val ringStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = accent
    }
    val pinCore = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    val pinBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.WHITE
    }
    canvas.drawCircle(cx, cy, 88f, outerRing)
    canvas.drawCircle(cx, cy, 48f, innerRing)
    canvas.drawCircle(cx, cy, 48f, ringStroke)
    canvas.drawCircle(cx, cy, 14f, pinCore)
    canvas.drawCircle(cx, cy, 14f, pinBorder)

    canvas.restore()

    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0x33FFFFFF
    }
    canvas.drawRoundRect(rect, 28f, 28f, borderPaint)
}

private fun drawMetricCard(canvas: Canvas, rect: RectF, title: String, value: String) {
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF17222D.toInt() }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = 0x29FFFFFF
    }
    canvas.drawRoundRect(rect, 22f, 22f, bgPaint)
    canvas.drawRoundRect(rect, 22f, 22f, borderPaint)

    val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9EB3C2.toInt()
        textSize = 21f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val valuePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    canvas.drawText(title, rect.left + 26f, rect.top + 48f, titlePaint)
    canvas.drawText(value, rect.left + 26f, rect.top + 106f, valuePaint)
}

private fun severityAccentColor(severity: MmiSeverity): Int = when (severity) {
    MmiSeverity.SEVERE -> 0xFFF31D1D.toInt()
    MmiSeverity.MODERATE -> 0xFFF39F1D.toInt()
}

private fun severityContainerColor(severity: MmiSeverity): Int = when (severity) {
    MmiSeverity.SEVERE -> 0xFF460808.toInt()
    MmiSeverity.MODERATE -> 0xFF462C08.toInt()
}
