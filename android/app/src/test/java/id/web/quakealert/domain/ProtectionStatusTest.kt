// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the copy of the ongoing status notification, because that notification is the
 * app's standing claim about itself: it is read when nothing is happening, which is
 * exactly when the user cannot check it against anything.
 *
 * The rule under test is that a claim of protection is only made when every condition
 * holds, and that the worst problem is the one shown collapsed.
 */
class ProtectionStatusTest {

    private fun status(
        alertsEnabled: Boolean = true,
        notificationsPermitted: Boolean = true,
        autoSyncEnabled: Boolean = true,
        batteryUnrestricted: Boolean = true,
        lastSyncLabel: String? = "2 minutes ago",
        lastAlertLabel: String? = null,
        radiusLabel: String = "200 km",
        fullscreenIntentGranted: Boolean = true,
        locationPermitted: Boolean = true,
        isOnline: Boolean = true
    ) = ProtectionStatus(
        alertsEnabled = alertsEnabled,
        notificationsPermitted = notificationsPermitted,
        autoSyncEnabled = autoSyncEnabled,
        batteryUnrestricted = batteryUnrestricted,
        lastSyncLabel = lastSyncLabel,
        lastAlertLabel = lastAlertLabel,
        radiusLabel = radiusLabel,
        fullscreenIntentGranted = fullscreenIntentGranted,
        locationPermitted = locationPermitted,
        isOnline = isOnline
    )

    @Test
    fun `everything in place is the only all-clear`() {
        assertEquals("Earthquake protection active", status().headline())
        assertTrue(status().deliverable)
    }

    @Test
    fun `healthy body names the coverage radius`() {
        val lines = status().lines()
        assertTrue(lines.contains("Watching within 200 km of you."))
    }

    @Test
    fun `a revoked grant outranks every other problem`() {
        // The one state where the app is silent no matter what it wants, so it must win
        // the headline even when the user's own switch is also off.
        val blocked = status(notificationsPermitted = false, alertsEnabled = false)
        assertEquals("Alerts blocked by system settings", blocked.headline())
        assertFalse(blocked.deliverable)
    }

    @Test
    fun `the user's own switch is reported as theirs, not as a fault`() {
        val off = status(alertsEnabled = false)
        assertEquals("Earthquake protection disabled", off.headline())
        assertTrue(off.lines().contains("Earthquake warnings are turned off. Re-enable them in Settings."))
        assertFalse(off.deliverable)
    }

    @Test
    fun `no position means no claim of protection`() {
        assertEquals(
            "Watching, but your location is not set",
            status(lastSyncLabel = null).headline()
        )
    }

    @Test
    fun `battery optimisation is a late alert, not a blocked one`() {
        assertEquals(
            "Watching, but alerts may arrive late",
            status(batteryUnrestricted = false).headline()
        )
    }

    @Test
    fun `offline status replaces active headline and coverage line`() {
        val offline = status(isOnline = false)
        assertEquals("Offline, alerts cannot be delivered", offline.headline())
        assertTrue(offline.deliverable)
        val lines = offline.lines()
        assertEquals(2, lines.size)
        assertEquals("No internet connection. Alerts will resume when back online.", lines.first())

        assertEquals(
            "Alerts blocked by system settings",
            status(notificationsPermitted = false, isOnline = false).headline()
        )
        assertEquals(
            "Earthquake protection disabled",
            status(alertsEnabled = false, isOnline = false).headline()
        )
    }

    @Test
    fun `auto sync off is named beside the position it affects`() {
        assertTrue(
            status(autoSyncEnabled = false).lines()
                .contains("Auto sync is off. Your location is from 2 minutes ago.")
        )
        assertTrue(
            status(autoSyncEnabled = false, lastSyncLabel = null).lines()
                .contains("Your location has not synced and auto sync is off.")
        )
    }

    @Test
    fun `all clear is one line, and problems replace it one for one`() {
        // The point of the redesign: a healthy app is a single calm row plus the last-alert
        // line, not a four-row audit, and every row beyond that is a thing the user can act
        // on. So one problem is the same height as none — it takes the all-clear's place —
        // and four problems are four rows.
        val clear = status().lines()
        assertEquals(2, clear.size)
        assertEquals("Watching within 200 km of you.", clear.first())

        assertEquals(2, status(batteryUnrestricted = false).lines().size)
        assertEquals(2, status(alertsEnabled = false).lines().size)
        assertEquals(2, status(lastSyncLabel = null).lines().size)
        assertEquals(3, status(alertsEnabled = false, batteryUnrestricted = false).lines().size)
        assertEquals(
            5,
            status(
                alertsEnabled = false,
                notificationsPermitted = false,
                autoSyncEnabled = false,
                batteryUnrestricted = false,
                lastSyncLabel = null
            ).lines().size
        )
    }

    @Test
    fun `the worst problem leads the body, matching the collapsed headline`() {
        // StatusNotifier shows lines.first() collapsed, so the two must agree about which
        // problem matters most.
        val blocked = status(notificationsPermitted = false, batteryUnrestricted = false)
        assertEquals(
            "Notifications are blocked in system settings, so alerts cannot arrive.",
            blocked.lines().first()
        )
    }

    @Test
    fun `the last alert is always answered, including when there has been none`() {
        // "Nothing yet" is the reassuring answer to the only question a user asks during a
        // quiet month, so the line is present in both states rather than appearing once an
        // alert has fired.
        assertEquals("No alerts since you installed QuakeAlert.", status().lines().last())
        assertEquals(
            "Last alert: Intensity IV near Cianjur, 20 minutes ago",
            status(lastAlertLabel = "Intensity IV near Cianjur, 20 minutes ago").lines().last()
        )
    }

    @Test
    fun `disabled full-screen alerts surface as degraded rather than all clear`() {
        val fsiOff = status(fullscreenIntentGranted = false)
        assertEquals("Watching, full-screen alerts off", fsiOff.headline())
        assertTrue(
            fsiOff.lines().contains(
                "Full-screen alerts are off, so warnings cannot wake the lock screen."
            )
        )
        assertFalse(fsiOff.lines().contains("Watching within 200 km of you."))
        assertTrue(fsiOff.deliverable)
    }

    @Test
    fun `missing location permission degrades readiness and missingPermissions preserves priority order`() {
        val locOff = status(locationPermitted = false)
        assertEquals("Watching, but location permission is off", locOff.headline())
        assertTrue(
            locOff.lines().contains(
                "Location permission is off, so your position cannot update automatically."
            )
        )
        assertFalse(locOff.lines().contains("Watching within 200 km of you."))

        val allMissing = status(
            notificationsPermitted = false,
            fullscreenIntentGranted = false,
            batteryUnrestricted = false,
            locationPermitted = false
        ).missingPermissions()
        assertEquals(
            listOf(
                MissingPermission.NOTIFICATIONS,
                MissingPermission.FULLSCREEN_INTENTS,
                MissingPermission.BATTERY_OPTIMIZATION,
                MissingPermission.LOCATION
            ),
            allMissing
        )
    }
}
