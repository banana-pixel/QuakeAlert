// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import id.web.quakealert.data.network.model.AppVersionDto

/**
 * Evaluated Android app update metadata when a newer release exists.
 *
 * Strictly advisory and non-blocking (S1): update state never gates, delays,
 * or suppresses earthquake warnings.
 */
data class AppUpdateInfo(
    val latestVersionCode: Int,
    val latestVersionName: String,
    val isRequired: Boolean,
    val downloadUrl: String,
    val releaseNotes: String?,
) {
    val isOptional: Boolean get() = !isRequired
}

/**
 * Compares [dto] against [currentVersionCode], returning [AppUpdateInfo] only
 * when a valid newer release with a safe HTTPS download URL is available.
 */
fun evaluateAppUpdate(
    dto: AppVersionDto,
    currentVersionCode: Int,
): AppUpdateInfo? {
    if (!dto.configured) return null
    if (dto.latestVersionCode <= currentVersionCode) return null

    val versionName = dto.latestVersionName.trim()
    val url = dto.downloadUrl.trim()
    if (versionName.isEmpty() || !isSafeUpdateDownloadUrl(url)) return null

    return AppUpdateInfo(
        latestVersionCode = dto.latestVersionCode,
        latestVersionName = versionName,
        isRequired = dto.minSupportedVersionCode > currentVersionCode,
        downloadUrl = url,
        releaseNotes = dto.releaseNotes.trim().takeIf { it.isNotEmpty() },
    )
}

internal fun isSafeUpdateDownloadUrl(url: String): Boolean {
    if (!url.startsWith("https://", ignoreCase = true)) return false
    val hostAndPath = url.substringAfter("://", missingDelimiterValue = "")
    return hostAndPath.isNotEmpty() && !hostAndPath.startsWith("/") && !hostAndPath.any { it.isWhitespace() }
}
