// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import androidx.compose.runtime.Immutable
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.UnitSystem
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.ui.common.ErrorCopy
import id.web.quakealert.ui.common.QuakeFilterState

/**

 * Modified Mercalli Intensity severity buckets used to colour the MMI badge and
 * intensity label on a history card. The Figma design shows two treatments:
 * a moderate (orange) and a severe (red) variant.
 */
enum class MmiSeverity { MODERATE, SEVERE }

/**
 * Human-readable name for the bucket, shown as the "Intensity" metric in the
 * Earthquake Details overlay (Figma node 124:1130). Derived from [MmiSeverity]
 * rather than stored on [QuakeHistoryItem] so the overlay's intensity label can
 * never drift out of step with the badge colour it sits next to.
 */
val MmiSeverity.label: String
    get() = label(DisplayLanguage.EN)

/**
 * Human-readable severity name in [lang]. Indonesian branch (B2): baku BMKG
 * memakai "ringan/sedang/kuat" untuk tingkat guncangan.
 */
fun MmiSeverity.label(lang: DisplayLanguage): String {
    if (lang == DisplayLanguage.ID) return labelId()
    return when (this) {
        MmiSeverity.MODERATE -> "Moderate"
        MmiSeverity.SEVERE -> "Severe"
    }
}

private fun MmiSeverity.labelId(): String = when (this) {
    MmiSeverity.MODERATE -> "Sedang"
    MmiSeverity.SEVERE -> "Kuat"
}

/**
 * A single earthquake history entry. Rendered compactly by [QuakeHistoryCard] in
 * the list and in full by [id.web.quakealert.ui.common.QuakeEventDetailModal] when the row is tapped, so it holds
 * both the list-row fields and the detail-only ones.
 *
 * Every field is already display-formatted: this is a UI-state DTO, and keeping
 * formatting out of the composables means the overlay and the card cannot render
 * the same value two different ways.
 *
 * @param id stable identity for list keys.
 * @param intensity Roman-numeral MMI label (e.g. "VII").
 * @param severity drives the badge/accent colour and the overlay's intensity
 *   metric via [MmiSeverity.label].
 * @param location human-readable epicentre (e.g. "Bandung, West Java, ID").
 * @param date formatted date (e.g. "20 Jun 2026").
 * @param time formatted time incl. zone (e.g. "07:19:18 WIB").
 * @param distanceKm distance from the user in kilometres, or null when the device
 *   has never synced a position (canonical data; the displayed "20 km Away" /
 *   "12 mi Away" pill is formatted per [UnitSystem] at the display boundary by
 *   [distanceLabel]). Null rather than 0, because 0 km reads as *at the epicentre*
 *   — the single most alarming value the card could print for a fact we simply do
 *   not have.
 * @param relativeTime coarse age of the event (e.g. "2 months ago"), detail only.
 * @param pgaLabel peak ground acceleration incl. unit (e.g. "61.5 gal"), detail only.
 * @param reportingNodesLabel how many stations reported the shaking (e.g. "3
 *   stations"), detail only. Stands where a shaking duration used to: the REST
 *   contract carries none (the firmware sends `dur_ms`, but `earthquake_events` has
 *   no column for it), and a cell that always read "-" taught nobody anything,
 *   while the node count says how much to trust the reading.
 * @param coordinates centroid latitude/longitude (e.g. "41.40338, 2.17403"),
 *   detail only.
 * @param latitude raw centroid latitude in WGS84. Kept alongside the formatted
 *   [coordinates] string rather than parsed back out of it, because the detail
 *   overlay's basemap needs a number and re-parsing a display string is how a
 *   locale that writes decimals with a comma silently loses the epicentre.
 * @param longitude raw centroid longitude in WGS84; see [latitude].
 */
@Immutable
data class QuakeHistoryItem(

    val id: String,
    val intensity: String,
    val severity: MmiSeverity,
    val location: String,
    val date: String,
    val time: String,
    val distanceKm: Int?,
    val relativeTime: String,
    val pgaLabel: String,
    val reportingNodesLabel: String,
    val coordinates: String,
    val latitude: Double,
    val longitude: Double,
)

/**
 * The distance pill's text, in the user's unit, or the honest absence.
 *
 * One implementation for the list card, the detail overlay and the share sheet, so
 * the three cannot disagree about a quake whose distance is unknown.
 */
fun QuakeHistoryItem.distanceLabel(
    unitSystem: UnitSystem,
    lang: DisplayLanguage = DisplayLanguage.EN,
): String = distanceKm?.let {
    val away = if (lang == DisplayLanguage.ID) distanceAwayId() else "Away"
    "${unitSystem.formatDistance(it)} $away"
} ?: if (lang == DisplayLanguage.ID) distanceUnknownId() else "Distance unknown"

// Indonesian branches (B2).
private fun distanceAwayId(): String = "dari Anda"
private fun distanceUnknownId(): String = "Jarak tidak diketahui"

/**
 * Combined date + time line shown in the detail overlay's banner (Figma node
 * 124:1133), which joins the two fields the list card stacks on separate lines.
 */
val QuakeHistoryItem.timestampLabel: String
    get() = "$date  •  $time"

/**
 * Standard BMKG (ID) / USGS (EN) impact description for a Roman-numeral MMI
 * intensity level. Shared between the Event Detail modal and the 1:1 Share Card.
 */
fun mmiImpactDescription(
    mmi: String,
    lang: DisplayLanguage = DisplayLanguage.EN,
): String? {
    val normalized = mmi.trim().uppercase()
    if (lang == DisplayLanguage.ID) {
        return when (normalized) {
            "I" -> "Tidak dirasakan, kecuali dalam keadaan luar biasa"
            "II" -> "Dirasakan sebagian orang, benda ringan bergoyang"
            "III" -> "Terasa nyata di dalam rumah, seperti truk lewat"
            "IV" -> "Dirasakan banyak orang, jendela dan perabot berderik"
            "V" -> "Dirasakan hampir semua orang, barang bergeser"
            "VI" -> "Semua merasakan, plester dinding dapat retak ringan"
            "VII" -> "Kerusakan ringan hingga sedang pada bangunan"
            "VIII" -> "Kerusakan cukup berat, dinding dapat retak atau roboh"
            "IX", "X", "XI", "XII" -> "Kerusakan berat pada bangunan dan infrastruktur"
            else -> null
        }
    }
    return when (normalized) {
        "I" -> "Not felt except by a very few under special conditions"
        "II" -> "Felt by a few people at rest; hanging objects swing"
        "III" -> "Felt quite noticeably indoors, like a passing truck"
        "IV" -> "Felt by many indoors; dishes and windows rattle"
        "V" -> "Felt by nearly everyone; unstable objects overturned"
        "VI" -> "Felt by all; slight damage to plaster and walls"
        "VII" -> "Negligible to moderate damage in buildings"
        "VIII" -> "Considerable damage in ordinary structures"
        "IX", "X", "XI", "XII" -> "Severe structural damage to buildings"
        else -> null
    }
}

/**
 * Plain-text summary shared by `Intent.ACTION_SEND` (as caption alongside the
 * 1:1 PNG card, or standalone fallback) from both History and Warning screens.
 * Omits private user distance so shared posts never leak the sender's location.
 */
fun QuakeHistoryItem.toShareText(
    @Suppress("UNUSED_PARAMETER") unitSystem: UnitSystem = UnitSystem.METRIC,
    lang: DisplayLanguage = DisplayLanguage.EN,
): String = buildString {
    val impact = mmiImpactDescription(intensity, lang)
    val mapsUrl = "https://maps.google.com/?q=$latitude,$longitude"
    if (lang == DisplayLanguage.ID) {
        appendLine("*QuakeAlert - Laporan Gempa*")
        appendLine("Lokasi: $location")
        append("Intensitas: MMI $intensity (${severity.label(DisplayLanguage.ID)})")
        if (impact != null) append(" - $impact")
        appendLine()
        appendLine("Waktu: $timestampLabel")
        appendLine("PGA (Maks): $pgaLabel | Stasiun: $reportingNodesLabel")
        appendLine("Peta: $mapsUrl")
        append("Unduh QuakeAlert: https://quakealert.web.id")
        return@buildString
    }
    appendLine("*QuakeAlert - Earthquake Report*")
    appendLine("Location: $location")
    append("Intensity: MMI $intensity (${severity.label(DisplayLanguage.EN)})")
    if (impact != null) append(" - $impact")
    appendLine()
    appendLine("Time: $timestampLabel")
    appendLine("PGA (Max): $pgaLabel | Stations: $reportingNodesLabel")
    appendLine("Map: $mapsUrl")
    append("Get QuakeAlert: https://quakealert.web.id")
}

/**
 * Immutable UI state for the History screen. Hoisted into [HistoryViewModel] and
 * consumed by the stateless [HistoryScreen]. The filter is the shared
 * [QuakeFilterState] common to History and Sensors.
 *
 * [isLoading], [isError] and [errorCopy] form the screen's state machine: the
 * body renders exactly one of loading / error / empty / content. The header's
 * network badge is not derived here — it reads the global
 * [id.web.quakealert.domain.ServerConnectionState] so every tab agrees about it.
 *
 * @param isLoading true while the history feed is in flight.
 * @param isError true when the last load failed; pairs with [errorCopy].
 * @param errorCopy classified failure copy from
 *   [id.web.quakealert.ui.common.errorCopy], rendered by
 *   [id.web.quakealert.ui.common.QuakeErrorState], or null when there is no error.
 * @param unitSystem distance unit system (Metric / Imperial), persisted via
 *   [id.web.quakealert.data.AppSettingsRepository] and shared with the Sensors
 *   and Settings screens.
 * @param filter the criteria in force, shared with the Sensors tab through
 *   [id.web.quakealert.ui.common.QuakeFilterViewModel]. Every one of them is a
 *   *server-side* filter — the query to `/events` carries the `range_km` trio,
 *   `min_pga` and `since` — so a matching event on page 3 is never lost behind
 *   twenty rows that were fetched and then hidden, and each page arrives full so
 *   pagination keeps working.
 * @param needsPosition true when the feed is filtered to "Near" and the device has
 *   never synced a position, so there is nothing to measure a radius from. Its own
 *   flag rather than an empty list: no request is issued at all in this state, and
 *   the screen offers a sync instead of a reset.
 * @param isLoadingMore true while the next page is in flight; distinct from
 *   [isLoading] so appending does not blank the list already on screen.
 * @param isRefreshing true while a pull-to-refresh is in flight. A third loading
 *   flag rather than a reuse of [isLoading], for the same reason [isLoadingMore] is
 *   its own: the list the user just pulled must stay on screen under the indicator,
 *   while [isLoading] swaps the body for a skeleton.
 * @param hasMore whether another page might exist. The response carries no total,
 *   so this is inferred: a short page means the end.
 * @param selectedEvent the event whose [id.web.quakealert.ui.common.QuakeEventDetailModalDialog] overlay is open,
 *   or null when no overlay is showing. Holding the item itself rather than an id
 *   keeps the overlay a pure function of the state it is handed.
 */
@Immutable
data class HistoryUiState(

    val isLoading: Boolean = false,
    val isError: Boolean = false,
    val errorCopy: ErrorCopy? = null,
    val filter: QuakeFilterState = QuakeFilterState(),
    val unitSystem: UnitSystem = UnitSystem.METRIC,
    val items: List<QuakeHistoryItem> = emptyList(),
    val needsPosition: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isRefreshing: Boolean = false,
    val hasMore: Boolean = false,
    val selectedEvent: QuakeHistoryItem? = null,
)
