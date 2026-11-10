// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore

/**
 * Dedicated Jetpack DataStore file name for the persistent terminal earthquake ledger
 * (CKPT-T04-058 D4 / L6).
 *
 * Physically isolated from `quakealert_app_settings` ([id.web.quakealert.data.AppSettingsRepository])
 * and `quakealert_session` ([SessionStore]) so that a corrupted ledger file or
 * [ReplaceFileCorruptionHandler] reset can never wipe user notification preferences,
 * language settings, or authentication tokens.
 */
const val TERMINAL_LEDGER_DATASTORE_NAME: String = "quakealert_terminal_ledger"

val KEY_TERMINAL_ENTRIES_SET: Preferences.Key<Set<String>> =
    stringSetPreferencesKey("terminal_tombstone_set_v1")

val KEY_REAL_SAT_RECORD: Preferences.Key<String> =
    stringPreferencesKey("real_sat_record_v1")

val KEY_TEST_SAT_RECORD: Preferences.Key<String> =
    stringPreferencesKey("test_sat_record_v1")

val KEY_PARTIAL_CORRUPT_DEADLINE: Preferences.Key<String> =
    stringPreferencesKey("partial_corrupt_deadline_v1")

val KEY_FILE_CORRUPT_DEADLINE: Preferences.Key<String> =
    stringPreferencesKey("file_corrupt_deadline_v1")

val KEY_FILE_RESET_ON_CORRUPTION: Preferences.Key<Boolean> =
    booleanPreferencesKey("file_reset_on_corruption_v1")

/**
 * Creates the [ReplaceFileCorruptionHandler] for the terminal ledger DataStore (CKPT-T04-058 L6).
 *
 * When the underlying `.preferences_pb` file cannot be parsed by protobuf, DataStore replaces
 * only the ledger file with a fresh [Preferences] instance containing
 * `[KEY_FILE_RESET_ON_CORRUPTION] = true`, signaling [TerminalLedgerStorage] to enter
 * `DEGRADED_FILE_CORRUPTION` for one monotonic horizon window.
 */
fun createTerminalLedgerCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
    ReplaceFileCorruptionHandler {
        preferencesOf(KEY_FILE_RESET_ON_CORRUPTION to true)
    }

/**
 * Process-wide singleton [DataStore] for the persistent terminal ledger.
 */
val Context.terminalLedgerDataStore: DataStore<Preferences> by preferencesDataStore(
    name = TERMINAL_LEDGER_DATASTORE_NAME,
    corruptionHandler = createTerminalLedgerCorruptionHandler(),
)
