// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SessionStoreInstrumentedTest {

    private val scopes = mutableListOf<CoroutineScope>()
    private val tempFiles = mutableListOf<File>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        tempFiles.forEach { it.delete() }
    }

    @Test
    fun androidKeystoreCipherEncryptsAndDecryptsRoundTrip() {
        val cipher = AndroidKeystoreTokenCipher(keyAlias = "quakealert_test_keystore_v1")
        val plaintext = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.test.signature"

        val encrypted = cipher.encrypt(plaintext)
        assertNotEquals(plaintext, encrypted)
        assertEquals(plaintext, cipher.decrypt(encrypted))
    }

    @Test
    fun sessionStoreEncryptsAndMigratesWithRealAndroidKeystore() = runBlocking {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(appContext.cacheDir, "session_instrumented_${System.nanoTime()}.preferences_pb")
        tempFiles += file
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope

        val ds = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        val cipher = AndroidKeystoreTokenCipher(keyAlias = "quakealert_test_keystore_v1")
        val store = SessionStore(ds, cipher)

        val session = StoredSession(
            token = "real-keystore-jwt-token",
            userId = "user-inst-1",
            pseudonym = "Bromo-9",
            expiresAtMs = 1_850_000_000_000L,
        )
        store.saveSession(session)

        val raw = ds.data.first()[stringPreferencesKey("auth_token")]!!
        assertTrue(raw.startsWith("enc:v1:"))
        assertFalse(raw.contains(session.token))
        assertEquals(session, store.readSession())

        // Legacy plaintext migration path
        ds.edit { prefs ->
            prefs[stringPreferencesKey("auth_token")] = "legacy-plain-jwt"
        }
        assertEquals("legacy-plain-jwt", store.readSession()?.token)
        val migrated = ds.data.first()[stringPreferencesKey("auth_token")]!!
        assertTrue(migrated.startsWith("enc:v1:"))
        assertFalse(migrated.contains("legacy-plain-jwt"))
        assertEquals("legacy-plain-jwt", store.readSession()?.token)

        store.clearSession()
        assertNull(store.readSession())
    }
}
