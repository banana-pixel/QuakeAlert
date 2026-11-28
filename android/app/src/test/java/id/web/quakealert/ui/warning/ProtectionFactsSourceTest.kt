// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtectionFactsSourceTest {

    @Test
    fun `initial emission reflects persisted toggle and OS grant`() = runBlocking {
        val alertsEnabled = MutableStateFlow(false)
        val source = ProtectionFactsSource(
            alertsEnabled = alertsEnabled,
            readNotificationsPermitted = { false }
        )

        assertEquals(
            ProtectionFacts(alertsEnabled = false, notificationsPermitted = false),
            source.flow.first()
        )
    }

    @Test
    fun `refresh updates notificationsPermitted after background revoke and re-grant`() = runBlocking {
        val alertsEnabled = MutableStateFlow(true)
        var granted = true
        val source = ProtectionFactsSource(
            alertsEnabled = alertsEnabled,
            readNotificationsPermitted = { granted }
        )

        assertEquals(
            ProtectionFacts(alertsEnabled = true, notificationsPermitted = true),
            source.flow.first()
        )

        granted = false
        source.refresh()
        assertEquals(
            ProtectionFacts(alertsEnabled = true, notificationsPermitted = false),
            source.flow.first()
        )

        granted = true
        source.refresh()
        assertEquals(
            ProtectionFacts(alertsEnabled = true, notificationsPermitted = true),
            source.flow.first()
        )
    }

    @Test
    fun `alertsEnabled toggle changes preserve refreshed OS grant`() = runBlocking {
        val alertsEnabled = MutableStateFlow(true)
        var granted = false
        val source = ProtectionFactsSource(
            alertsEnabled = alertsEnabled,
            readNotificationsPermitted = { granted }
        )

        assertEquals(
            ProtectionFacts(alertsEnabled = true, notificationsPermitted = false),
            source.flow.first()
        )

        alertsEnabled.value = false
        assertEquals(
            ProtectionFacts(alertsEnabled = false, notificationsPermitted = false),
            source.flow.first()
        )

        granted = true
        source.refresh()
        assertEquals(
            ProtectionFacts(alertsEnabled = false, notificationsPermitted = true),
            source.flow.first()
        )
    }
}
