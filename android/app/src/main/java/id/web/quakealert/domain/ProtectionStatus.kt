// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

/**
 * Critical OS permissions / exemptions required for reliable earthquake alert delivery
 * and aiming, ordered from highest impact to lowest.
 */
enum class MissingPermission {
    NOTIFICATIONS,
    FULLSCREEN_INTENTS,
    BATTERY_OPTIMIZATION,
    LOCATION
}

/**
 * Computes the ordered list of currently missing OS permissions / exemptions.
 */
fun computeMissingPermissions(
    notificationsPermitted: Boolean,
    fullscreenIntentGranted: Boolean,
    batteryUnrestricted: Boolean,
    locationPermitted: Boolean,
): List<MissingPermission> = buildList {
    if (!notificationsPermitted) add(MissingPermission.NOTIFICATIONS)
    if (!fullscreenIntentGranted) add(MissingPermission.FULLSCREEN_INTENTS)
    if (!batteryUnrestricted) add(MissingPermission.BATTERY_OPTIMIZATION)
    if (!locationPermitted) add(MissingPermission.LOCATION)
}

/**
 * What the app can honestly claim about alert delivery right now, reduced from the
 * flags the user can change and the grants the OS controls.
 *
 * Pure and Android-free so it can be asserted directly in tests: the notification it
 * feeds is the one surface that speaks for the app while nothing is happening, and a
 * status line that overstates readiness is worse than no line at all. Every field is
 * a fact the app already holds; nothing here is inferred or probed.
 *
 * @param alertsEnabled the user's own alert switch in Settings.
 * @param notificationsPermitted the OS `POST_NOTIFICATIONS` grant. False means every
 *   alert is dropped by the system no matter what the app does.
 * @param autoSyncEnabled whether the position refreshes itself, so alert targeting
 *   keeps up with the user.
 * @param batteryUnrestricted whether the app is exempt from battery optimisation.
 *   Under Doze a push can be held to the next maintenance window, which for an
 *   earthquake is indistinguishable from never arriving.
 * @param lastSyncLabel human-readable age of the stored position ("2 minutes ago"),
 *   or null when no position has ever been synced.
 * @param lastAlertLabel the last alert this device showed, already formatted
 *   ("Intensity IV near Cianjur, 20 minutes ago"), or null when it has never shown one.
 * @param radiusLabel the fixed alert radius in the user's unit system ("200 km"),
 *   for the healthy-state body line. The domain stays unit-blind: callers format
 *   from [SafetyPolicy.ALERT_RADIUS_KM] with the same formatter History uses.
 * @param fullscreenIntentGranted whether the OS allows full-screen lock-screen alerts
 *   (`USE_FULL_SCREEN_INTENT`, API 34+ special app access). False degrades locked delivery
 *   to heads-up notifications without auto-opening `WarningActivity`.
 * @param locationPermitted whether `ACCESS_FINE_LOCATION` or `ACCESS_COARSE_LOCATION` is granted.
 * @param isOnline whether the device currently has a validated internet connection.
 */
data class ProtectionStatus(
    val alertsEnabled: Boolean,
    val notificationsPermitted: Boolean,
    val autoSyncEnabled: Boolean,
    val batteryUnrestricted: Boolean,
    val lastSyncLabel: String?,
    val lastAlertLabel: String? = null,
    val radiusLabel: String = "",
    val fullscreenIntentGranted: Boolean = true,
    val locationPermitted: Boolean = true,
    val isOnline: Boolean = true
) {

    /** Whether an alert would reach the screen at all: the user's switch and the grant. */
    val deliverable: Boolean get() = alertsEnabled && notificationsPermitted

    fun missingPermissions(): List<MissingPermission> = computeMissingPermissions(
        notificationsPermitted = notificationsPermitted,
        fullscreenIntentGranted = fullscreenIntentGranted,
        batteryUnrestricted = batteryUnrestricted,
        locationPermitted = locationPermitted
    )

    /**
     * The single line shown collapsed in the shade, worst problem first.
     *
     * Ordered by what it costs the user: a revoked grant silences everything, their
     * own switch is the next most total, then missing location access or an absent
     * position (alerts arrive but cannot be aimed), then a delivery that may merely be
     * late or cannot wake the lock screen in full screen.
     */
    fun headline(lang: DisplayLanguage = DisplayLanguage.EN): String =
        if (lang == DisplayLanguage.ID) headlineId() else headlineEn()

    // Indonesian branch (B2). Acuan: string sistem Android ("Pengaturan").
    private fun headlineId(): String = when {
        !notificationsPermitted -> "Peringatan diblokir oleh pengaturan sistem"
        !alertsEnabled -> "Peringatan gempa nonaktif"
        !isOnline -> "Offline, peringatan tidak dapat diterima"
        !locationPermitted -> "Memantau, tetapi izin lokasi mati"
        lastSyncLabel == null -> "Memantau, tetapi lokasi Anda belum diatur"
        !batteryUnrestricted -> "Memantau, tetapi peringatan bisa terlambat"
        !fullscreenIntentGranted -> "Memantau, peringatan layar penuh nonaktif"
        else -> "Perlindungan gempa aktif"
    }

    private fun headlineEn(): String = when {
        !notificationsPermitted -> "Alerts blocked by system settings"
        !alertsEnabled -> "Earthquake protection disabled"
        !isOnline -> "Offline, alerts cannot be delivered"
        !locationPermitted -> "Watching, but location permission is off"
        lastSyncLabel == null -> "Watching, but your location is not set"
        !batteryUnrestricted -> "Watching, but alerts may arrive late"
        !fullscreenIntentGranted -> "Watching, full-screen alerts off"
        else -> "Earthquake protection active"
    }

    /**
     * The expanded body: what is wrong, and what the app has done.
     *
     * Only problems are listed. The four-facts-always version read as a settings audit —
     * "Background delivery: unrestricted" is not news, and four rows of it buried the one
     * row that was — so a healthy app now collapses to a single reassurance and each
     * problem costs exactly one line, in the same order [headline] ranks them.
     *
     * The last line is the one thing a user of an early-warning app actually wonders
     * during a quiet month: whether it has ever fired. Present in both states, because
     * "nothing yet" is the reassuring answer and an absent line would only look like a
     * missing feature.
     */
    fun lines(lang: DisplayLanguage = DisplayLanguage.EN): List<String> =
        if (lang == DisplayLanguage.ID) linesId() else linesEn()

    // Indonesian branch (B2).
    private fun linesId(): List<String> = buildList {
        if (!notificationsPermitted) {
            add("Notifikasi diblokir di pengaturan sistem, sehingga peringatan tidak bisa masuk.")
        }
        if (!alertsEnabled) add("Peringatan gempa dimatikan. Nyalakan lagi di Pengaturan.")
        if (!isOnline) {
            add("Tidak ada koneksi internet. Peringatan akan aktif kembali saat online.")
        }
        if (!locationPermitted) {
            add("Izin lokasi mati, sehingga posisi tidak bisa diperbarui otomatis.")
        }
        if (lastSyncLabel == null) {
            add(
                if (autoSyncEnabled) {
                    "Lokasi Anda belum disinkronkan, sehingga peringatan tidak bisa disesuaikan dengan posisi Anda."
                } else {
                    "Lokasi Anda belum disinkronkan dan sinkronisasi otomatis nonaktif."
                }
            )
        } else if (!autoSyncEnabled) {
            add("Sinkronisasi otomatis nonaktif. Lokasi Anda dari $lastSyncLabel.")
        }
        if (!batteryUnrestricted) {
            add("Optimasi baterai aktif, sehingga peringatan bisa tertahan.")
        }
        if (!fullscreenIntentGranted) {
            add("Izin layar penuh mati, sehingga peringatan tidak bisa muncul di layar kunci.")
        }
        if (deliverable && isOnline && lastSyncLabel != null && batteryUnrestricted && fullscreenIntentGranted && locationPermitted) {
            add("Memantau radius $radiusLabel dari lokasi Anda.")
        }
        add(lastAlertLabel?.let { "Peringatan terakhir: $it" } ?: "Belum ada peringatan sejak Anda memasang QuakeAlert.")
    }

    private fun linesEn(): List<String> = buildList {
            if (!notificationsPermitted) {
                add("Notifications are blocked in system settings, so alerts cannot arrive.")
            }
            if (!alertsEnabled) add("Earthquake warnings are turned off. Re-enable them in Settings.")
            if (!isOnline) {
                add("No internet connection. Alerts will resume when back online.")
            }
            if (!locationPermitted) {
                add("Location permission is off, so your position cannot update automatically.")
            }
        if (lastSyncLabel == null) {
                add(
                    if (autoSyncEnabled) {
                        "Your location has not synced yet, so alerts cannot be aimed."
                    } else {
                        "Your location has not synced and auto sync is off."
                    }
                )
            } else if (!autoSyncEnabled) {
                add("Auto sync is off. Your location is from $lastSyncLabel.")
            }
            if (!batteryUnrestricted) {
                add("Battery optimisation is on, which can hold an alert back.")
            }
            if (!fullscreenIntentGranted) {
                add("Full-screen alerts are off, so warnings cannot wake the lock screen.")
            }
            // All clear: one calm row instead of the absence of rows, which would leave
            // the expanded notification looking empty rather than looking fine.
            if (deliverable && isOnline && lastSyncLabel != null && batteryUnrestricted && fullscreenIntentGranted && locationPermitted) {
                add("Watching within $radiusLabel of you.")
            }
            add(lastAlertLabel?.let { "Last alert: $it" } ?: "No alerts since you installed QuakeAlert.")
        }
}
