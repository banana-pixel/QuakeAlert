// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import id.web.quakealert.domain.DisplayLanguage

/**
 * Every literal in the "Emergency Steps & Contacts" overlay, in one place.
 *
 * Built once per composition from the selected language, like every other
 * screen holder. This overlay used to read its copy from string resources
 * (values and values-in), which follow the *system* locale — so switching
 * the app to Indonesian while the phone stayed English left exactly this
 * screen untranslated. Pure and unit-testable.
 *
 * Acuan ID: booklet BMKG-JICA ("Lindungi diri Anda!", "Lindungi Kepala") dan
 * Buku Saku BPBD. Nomor teleponnya sendiri tetap data di
 * [id.web.quakealert.domain.EmergencyContacts], bukan copy.
 */
data class EmergencyStrings(
    val title: String,
    val tabDuring: String,
    val tabAfter: String,
    val duringTitle: String,
    val dropTitle: String,
    val dropDetail: String,
    val coverTitle: String,
    val coverDetail: String,
    val holdTitle: String,
    val holdDetail: String,
    val afterTitle: String,
    val aftershocks: String,
    val gas: String,
    val exit: String,
    val injuries: String,
    val contactsTitle: String,
    val contactsNote: String,
    val dialAction: (number: String) -> String,
    val positionTitle: String,
    val positionNote: String,
    val positionUnknown: String,
    val copyAction: String,
    val copiedAction: String,
    val offlineNote: String,
)

private fun emergencyStringsEn(): EmergencyStrings = EmergencyStrings(
    title = "Emergency Steps & Contacts",
    tabDuring = "During Quake",
    tabAfter = "After Quake",
    duringTitle = "While the ground is shaking",
    dropTitle = "1. Drop",
    dropDetail = "Drop to your hands and knees. Stay put and do not run outside.",
    coverTitle = "2. Cover",
    coverDetail = "Cover your head and neck under a sturdy table, away from glass.",
    holdTitle = "3. Hold on",
    holdDetail = "Hold on to your shelter until the shaking stops.",
    afterTitle = "Once the shaking stops",
    aftershocks = "Expect aftershocks; stay clear of cracked or damaged buildings.",
    gas = "Check for gas or electrical damage; do not touch switches if you smell gas.",
    exit = "Use stairs (never a lift) once it is safe to leave.",
    injuries = "Help anyone nearby who cannot move on their own.",
    contactsTitle = "Emergency numbers",
    contactsNote = "112 works on any GSM network (with or without a SIM).",
    dialAction = { number -> "Dial $number" },
    positionTitle = "Your last known position",
    positionNote = "Tap to copy coordinates if you need to share your location.",
    positionUnknown = "No position synced yet. Share a nearby landmark or street name instead.",
    copyAction = "Copy",
    copiedAction = "Copied",
    offlineNote = "Stored offline on your phone; works without internet.",
)

private fun emergencyStringsId(): EmergencyStrings = EmergencyStrings(
    title = "Langkah Darurat & Kontak",
    tabDuring = "Saat Gempa",
    tabAfter = "Setelah Gempa",
    duringTitle = "Saat tanah berguncang",
    dropTitle = "1. Menunduk",
    dropDetail = "Turun ke lantai dengan tangan dan lutut; jangan berlari keluar.",
    coverTitle = "2. Lindungi Kepala",
    coverDetail = "Berlindung di bawah meja kokoh, jauh dari kaca dan lemari.",
    holdTitle = "3. Berpegangan",
    holdDetail = "Pegang tempat berlindung sampai guncangan berhenti.",
    afterTitle = "Setelah guncangan berhenti",
    aftershocks = "Waspadai gempa susulan; jauhi bangunan yang retak atau rusak.",
    gas = "Cek kebocoran gas/listrik; jangan sentuh saklar jika tercium bau gas.",
    exit = "Keluar lewat tangga (jangan lift) setelah situasi aman.",
    injuries = "Bantu orang di dekat Anda yang kesulitan bergerak.",
    contactsTitle = "Nomor darurat",
    contactsNote = "112 berfungsi di semua jaringan GSM (dengan atau tanpa kartu SIM).",
    dialAction = { number -> "Hubungi $number" },
    positionTitle = "Posisi terakhir Anda",
    positionNote = "Ketuk untuk menyalin koordinat jika perlu membagikan lokasi Anda.",
    positionUnknown = "Belum ada posisi tersimpan. Sebutkan patokan atau nama jalan terdekat.",
    copyAction = "Salin",
    copiedAction = "Tersalin",
    offlineNote = "Tersimpan offline di ponsel, tetap dapat dibuka tanpa internet.",
)

internal fun emergencyStrings(lang: DisplayLanguage): EmergencyStrings = if (lang == DisplayLanguage.ID) emergencyStringsId() else emergencyStringsEn()
