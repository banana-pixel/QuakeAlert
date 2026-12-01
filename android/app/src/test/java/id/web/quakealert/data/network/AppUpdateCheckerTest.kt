// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.network

import id.web.quakealert.data.network.model.AppVersionDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateCheckerTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class InMemoryAppUpdateStorage(
        initialLastCheckMs: Long? = null,
        initialCachedJson: String? = null,
        initialDismissedCode: Int? = null,
        initialDismissedAtMs: Long? = null,
    ) : AppUpdateStorage {
        private var lastCheckMs: Long? = initialLastCheckMs
        private var cachedJson: String? = initialCachedJson
        private val dismissed = MutableStateFlow(initialDismissedCode)
        private val dismissedAt = MutableStateFlow(initialDismissedAtMs)

        override val dismissedUpdateVersionCode: Flow<Int?> = dismissed
        override val dismissedUpdateAtMs: Flow<Long?> = dismissedAt

        override suspend fun readLastAppUpdateCheckMs(): Long? = lastCheckMs

        override fun setLastAppUpdateCheckMs(epochMs: Long) {
            lastCheckMs = epochMs
        }

        override suspend fun readCachedAppVersionJson(): String? = cachedJson

        override fun setCachedAppVersionJson(payload: String?) {
            cachedJson = payload
        }

        override fun setDismissedUpdateVersionCode(versionCode: Int) {
            dismissed.value = versionCode
        }

        override fun setDismissedUpdateAtMs(epochMs: Long) {
            dismissedAt.value = epochMs
        }
    }

    private fun releaseDto(
        latestCode: Int = 7,
        latestName: String = "0.9.0-beta.6",
        minSupportedCode: Int = 6,
    ) = AppVersionDto(
        configured = true,
        latestVersionCode = latestCode,
        latestVersionName = latestName,
        minSupportedVersionCode = minSupportedCode,
        downloadUrl = "https://github.com/banana-pixel/QuakeAlert/releases/latest",
        releaseNotes = "Bug fixes",
    )

    @Test
    fun `checkIfStale respects 12h TTL and re-fetches once expired`() = runTest {
        var now = 1_000_000L
        var calls = 0
        val storage = InMemoryAppUpdateStorage()
        val checker =
            AppUpdateChecker(
                fetchAppVersion = {
                    calls++
                    Result.success(releaseDto(latestCode = 6 + calls))
                },
                settings = storage,
                json = json,
                scope = backgroundScope,
                currentVersionCode = 5,
                nowMs = { now },
            )

        advanceUntilIdle()
        checker.checkIfStale()
        assertEquals(1, calls)
        assertEquals(
            7,
            checker.state.value.availableUpdate
                ?.latestVersionCode,
        )

        // Within 12h TTL: skips network.
        now += AppUpdateChecker.CHECK_TTL_MS - 1L
        checker.checkIfStale()
        assertEquals(1, calls)

        // At TTL boundary: fetches again.
        now += 1L
        checker.checkIfStale()
        assertEquals(2, calls)
        assertEquals(
            8,
            checker.state.value.availableUpdate
                ?.latestVersionCode,
        )
    }

    @Test
    fun `hydrates cached update on cold start within TTL`() = runTest {
        val cached = json.encodeToString(releaseDto(latestCode = 7, latestName = "0.9.0-beta.6"))
        val storage =
            InMemoryAppUpdateStorage(
                initialLastCheckMs = 1_000L,
                initialCachedJson = cached,
            )
        var calls = 0
        val checker =
            AppUpdateChecker(
                fetchAppVersion = {
                    calls++
                    Result.success(releaseDto())
                },
                settings = storage,
                json = json,
                scope = backgroundScope,
                currentVersionCode = 5,
                nowMs = { 2_000L },
            )

        assertTrue(checker.isHydrated.first { it })
        assertEquals(
            "0.9.0-beta.6",
            checker.state.value.availableUpdate
                ?.latestVersionName,
        )
        checker.checkIfStale()
        assertEquals(0, calls)
    }

    @Test
    fun `checkNow reports outcomes and preserves cached update on failure`() = runTest {
        var response: Result<AppVersionDto> = Result.success(releaseDto(latestCode = 7))
        val checker =
            AppUpdateChecker(
                fetchAppVersion = { response },
                settings = InMemoryAppUpdateStorage(),
                json = json,
                scope = backgroundScope,
                currentVersionCode = 5,
                nowMs = { 10_000L },
            )
        advanceUntilIdle()

        assertEquals(UpdateCheckOutcome.UPDATE_AVAILABLE, checker.checkNow())
        assertNotNull(checker.state.value.availableUpdate)
        assertFalse(checker.state.value.isChecking)

        response = Result.failure(IOException("offline"))
        assertEquals(UpdateCheckOutcome.FAILED, checker.checkNow())
        assertNotNull(checker.state.value.availableUpdate)

        response = Result.success(releaseDto(latestCode = 5, minSupportedCode = 5))
        assertEquals(UpdateCheckOutcome.UP_TO_DATE, checker.checkNow())
        assertNull(checker.state.value.availableUpdate)
    }

    @Test
    fun `bannerUpdate stays non-dismissible when below min_supported_version_code`() = runTest {
        var latestCode = 7
        val storage = InMemoryAppUpdateStorage()
        val checkerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val checker =
            AppUpdateChecker(
                fetchAppVersion = { Result.success(releaseDto(latestCode = latestCode, minSupportedCode = 6)) },
                settings = storage,
                json = json,
                scope = checkerScope,
                currentVersionCode = 5,
                nowMs = { 50_000L },
            )

        val collectJob = backgroundScope.launch { checker.bannerUpdate.collect {} }
        assertEquals(UpdateCheckOutcome.UPDATE_AVAILABLE, checker.checkNow())
        assertEquals(7, checker.bannerUpdate.first { it != null }?.latestVersionCode)

        // Critical updates remain surfaced even if dismissOptionalUpdate is called.
        checker.dismissOptionalUpdate(7)
        assertEquals(7, checker.bannerUpdate.value?.latestVersionCode)

        latestCode = 8
        assertEquals(UpdateCheckOutcome.UPDATE_AVAILABLE, checker.checkNow())
        assertEquals(8, checker.bannerUpdate.first { it?.latestVersionCode == 8 }?.latestVersionCode)
        collectJob.cancel()
    }

    @Test
    fun `optional banner dismisses per version and re-shows on newer version`() = runTest {
        var latestCode = 6
        val storage = InMemoryAppUpdateStorage()
        val checkerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val checker =
            AppUpdateChecker(
                fetchAppVersion = { Result.success(releaseDto(latestCode = latestCode, minSupportedCode = 5)) },
                settings = storage,
                json = json,
                scope = checkerScope,
                currentVersionCode = 5,
                nowMs = { 60_000L },
            )

        val collectJob = backgroundScope.launch { checker.bannerUpdate.collect {} }
        assertEquals(UpdateCheckOutcome.UPDATE_AVAILABLE, checker.checkNow())
        val first = checker.bannerUpdate.first { it != null }
        assertEquals(6, first?.latestVersionCode)
        assertTrue(first!!.isOptional)

        checker.dismissOptionalUpdate(6)
        assertNull(checker.bannerUpdate.first { it == null })

        latestCode = 7
        assertEquals(UpdateCheckOutcome.UPDATE_AVAILABLE, checker.checkNow())
        assertEquals(7, checker.bannerUpdate.first { it?.latestVersionCode == 7 }?.latestVersionCode)
        collectJob.cancel()
    }

    @Test
    fun `AuthInterceptor skips public app version and healthz paths`() {
        assertTrue(AuthInterceptor.shouldSkipAuth("/api/v1/app/version", hasAuthHeader = false))
        assertTrue(AuthInterceptor.shouldSkipAuth("/healthz", hasAuthHeader = false))
        assertTrue(AuthInterceptor.shouldSkipAuth("/api/v1/auth/anonymous", hasAuthHeader = false))
        assertTrue(AuthInterceptor.shouldSkipAuth("/api/v1/events", hasAuthHeader = true))
        assertFalse(AuthInterceptor.shouldSkipAuth("/api/v1/events", hasAuthHeader = false))
        assertFalse(AuthInterceptor.shouldSkipAuth("/api/v1/chat/messages", hasAuthHeader = false))
    }
}
