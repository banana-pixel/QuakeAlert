// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    private class FakeTokenCipher : TokenCipher {
        override fun encrypt(plaintext: String): String =
            Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

        override fun decrypt(ciphertext: String): String =
            String(Base64.getDecoder().decode(ciphertext), Charsets.UTF_8)
    }

    private fun newStore(cipher: TokenCipher = FakeTokenCipher()): Pair<SessionStore, androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        val ds = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(tempFolder.newFolder(), "session_test.preferences_pb") }
        )
        return SessionStore(ds, cipher) to ds
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    @Test
    fun saveSessionEncryptsTokenAtRestAndDecryptsOnRead() = runTest {
        val (store, ds) = newStore()
        val session = StoredSession(
            token = "jwt-secret-token-value",
            userId = "user-123",
            pseudonym = "Merapi-42",
            expiresAtMs = 1_800_000_000_000L
        )

        store.saveSession(session)

        val rawStored = ds.data.first()[stringPreferencesKey("auth_token")]!!
        assertTrue(rawStored.startsWith("enc:v1:"))
        assertFalse(rawStored.contains("jwt-secret-token-value"))
        assertEquals(session, store.readSession())
    }

    @Test
    fun readSessionMigratesLegacyPlaintextToken() = runTest {
        val (store, ds) = newStore()
        ds.edit { prefs ->
            prefs[stringPreferencesKey("auth_token")] = "legacy-plaintext-jwt"
            prefs[stringPreferencesKey("auth_user_id")] = "user-old"
            prefs[stringPreferencesKey("auth_pseudonym")] = "Rinjani-7"
        }

        val loaded = store.readSession()
        assertEquals("legacy-plaintext-jwt", loaded?.token)

        val migratedRaw = ds.data.first()[stringPreferencesKey("auth_token")]!!
        assertTrue(migratedRaw.startsWith("enc:v1:"))
        assertFalse(migratedRaw.contains("legacy-plaintext-jwt"))
        assertEquals(loaded, store.readSession())
    }

    @Test
    fun corruptedEncryptedTokenReturnsNullSafely() = runTest {
        val failingCipher = object : TokenCipher {
            override fun encrypt(plaintext: String): String = plaintext
            override fun decrypt(ciphertext: String): String {
                error("Keystore key invalidated")
            }
        }
        val (store, ds) = newStore(failingCipher)
        ds.edit { prefs ->
            prefs[stringPreferencesKey("auth_token")] = "enc:v1:not-valid-ciphertext"
            prefs[stringPreferencesKey("auth_user_id")] = "user-broken"
        }

        assertNull(store.readSession())
    }
}
