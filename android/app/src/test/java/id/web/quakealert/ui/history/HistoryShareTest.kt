// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.history

import id.web.quakealert.data.UnitSystem
import id.web.quakealert.domain.DisplayLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryShareTest {

    private fun sampleItem(
        intensity: String = "V",
        distanceKm: Int? = 18,
    ) = QuakeHistoryItem(
        id = "ev-123",
        intensity = intensity,
        severity = MmiSeverity.MODERATE,
        location = "Bandung, West Java, ID",
        date = "05 Dec 2026",
        time = "10:15:00 WIB",
        distanceKm = distanceKm,
        relativeTime = "2 mins ago",
        pgaLabel = "42.5 gal",
        reportingNodesLabel = "5 sensors",
        coordinates = "-6.91750, 107.61910",
        latitude = -6.9175,
        longitude = 107.6191,
    )

    @Test
    fun `mmiImpactDescription returns localized description for valid roman numerals`() {
        val idDesc = mmiImpactDescription("iv", DisplayLanguage.ID)
        val enDesc = mmiImpactDescription("IV", DisplayLanguage.EN)

        assertNotNull(idDesc)
        assertNotNull(enDesc)
        assertTrue(idDesc!!.contains("Dirasakan banyak orang"))
        assertTrue(enDesc!!.contains("Felt by many indoors"))
        assertNull(mmiImpactDescription("UNKNOWN", DisplayLanguage.EN))
        assertNull(mmiImpactDescription("", DisplayLanguage.ID))
    }

    @Test
    fun `toShareText omits private user distance and includes public details and maps url`() {
        val item = sampleItem(intensity = "VI", distanceKm = 18)

        val textId = item.toShareText(UnitSystem.METRIC, DisplayLanguage.ID)
        assertTrue(textId.contains("MMI VI"))
        assertTrue(textId.contains("Bandung, West Java, ID"))
        assertTrue(textId.contains("42.5 gal"))
        assertTrue(textId.contains("Stasiun: 5 sensors"))
        assertTrue(textId.contains("https://maps.google.com/?q=-6.9175,107.6191"))
        assertTrue(textId.contains("https://quakealert.web.id"))
        assertTrue(textId.contains("Semua merasakan"))
        assertFalse("Share text must not contain em-dash", textId.contains('\u2014'))
        assertFalse("Share text must not leak private distance", textId.contains("18 km"))
        assertFalse("Share text must not leak private distance", textId.contains("dari Anda"))

        val textEn = item.toShareText(UnitSystem.IMPERIAL, DisplayLanguage.EN)
        assertEquals(true, textEn.contains("Felt by all"))
        assertFalse("Share text must not contain em-dash", textEn.contains('\u2014'))
        assertFalse("Share text must not leak private distance", textEn.contains("Away"))
        assertFalse("Share text must not leak private distance", textEn.contains("18"))
    }
}
