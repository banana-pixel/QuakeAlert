// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import id.web.quakealert.data.network.model.AppVersionDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateEvaluatorTest {
    @Test
    fun `returns null when server release metadata is not configured`() {
        val dto =
            AppVersionDto(
                configured = false,
                latestVersionCode = 99,
                latestVersionName = "9.9.9",
                downloadUrl = "https://github.com/banana-pixel/QuakeAlert/releases/latest",
            )
        assertNull(evaluateAppUpdate(dto, currentVersionCode = 5))
    }

    @Test
    fun `returns null when current version matches or exceeds latest`() {
        val base =
            AppVersionDto(
                configured = true,
                latestVersionCode = 5,
                latestVersionName = "0.9.0-beta.4",
                minSupportedVersionCode = 5,
                downloadUrl = "https://github.com/banana-pixel/QuakeAlert/releases/latest",
            )
        assertNull(evaluateAppUpdate(base, currentVersionCode = 5))
        assertNull(evaluateAppUpdate(base, currentVersionCode = 6))
    }

    @Test
    fun `rejects insecure or malformed download urls`() {
        val httpDto =
            AppVersionDto(
                configured = true,
                latestVersionCode = 6,
                latestVersionName = "0.9.0-beta.5",
                downloadUrl = "http://github.com/banana-pixel/QuakeAlert/releases/latest",
            )
        assertNull(evaluateAppUpdate(httpDto, currentVersionCode = 5))

        val blankDto = httpDto.copy(downloadUrl = "   ")
        assertNull(evaluateAppUpdate(blankDto, currentVersionCode = 5))

        val hostlessDto = httpDto.copy(downloadUrl = "https:///path")
        assertNull(evaluateAppUpdate(hostlessDto, currentVersionCode = 5))
    }

    @Test
    fun `returns optional update when version is newer and at least min supported`() {
        val dto =
            AppVersionDto(
                configured = true,
                latestVersionCode = 6,
                latestVersionName = " 0.9.0-beta.5 ",
                minSupportedVersionCode = 5,
                downloadUrl = " https://github.com/banana-pixel/QuakeAlert/releases/latest ",
                releaseNotes = "  ",
            )
        val info = evaluateAppUpdate(dto, currentVersionCode = 5)
        assertNotNull(info)
        assertEquals(6, info!!.latestVersionCode)
        assertEquals("0.9.0-beta.5", info.latestVersionName)
        assertFalse(info.isRequired)
        assertTrue(info.isOptional)
        assertEquals("https://github.com/banana-pixel/QuakeAlert/releases/latest", info.downloadUrl)
        assertNull(info.releaseNotes)
    }

    @Test
    fun `marks update recommended when current version is below min supported`() {
        val dto =
            AppVersionDto(
                configured = true,
                latestVersionCode = 7,
                latestVersionName = "0.9.0-beta.6",
                minSupportedVersionCode = 6,
                downloadUrl = "https://github.com/banana-pixel/QuakeAlert/releases/latest",
                releaseNotes = "Perbaikan sirene darurat.",
            )
        val info = evaluateAppUpdate(dto, currentVersionCode = 5)
        assertNotNull(info)
        assertTrue(info!!.isRequired)
        assertFalse(info.isOptional)
        assertEquals("Perbaikan sirene darurat.", info.releaseNotes)
    }
}
