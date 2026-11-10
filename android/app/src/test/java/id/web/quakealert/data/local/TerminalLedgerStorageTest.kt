// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import id.web.quakealert.device.SystemMonotonicClock
import id.web.quakealert.domain.ClockSnapshot
import id.web.quakealert.domain.ClockSource
import id.web.quakealert.domain.DeadlineRecord
import id.web.quakealert.domain.FakeClock
import id.web.quakealert.domain.IncomingFrameClassification
import id.web.quakealert.domain.LedgerStorageState
import id.web.quakealert.domain.TerminalDecision
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalLedgerStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createLedgerDataStore(
        scope: CoroutineScope,
        fileName: String = "quakealert_terminal_ledger.preferences_pb",
    ): Pair<File, DataStore<Preferences>> {
        val file = File(tempFolder.root, fileName)
        val ds = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope,
            produceFile = { file },
        )
        return file to ds
    }

    /**
     * Controllable [DataStore] wrapper for deterministic fault injection (IOException,
     * pre-commit crash simulation, slow hydration, or runtime exceptions).
     */
    private class FaultInjectingDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        var throwOnUpdate: Throwable? = null
        var updateGate: CompletableDeferred<Unit>? = null
        var onTransformCompleted: (() -> Unit)? = null
        var postTransformGate: CompletableDeferred<Unit>? = null

        override val data: Flow<Preferences> get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            updateGate?.await()
            throwOnUpdate?.let { throw it }
            return delegate.updateData { current ->
                val updated = transform(current)
                onTransformCompleted?.invoke()
                postTransformGate?.await()
                updated
            }
        }
    }

    @Test
    fun `T08_D3 reboot carry pre-commit crash simulation second-reboot expiry and bootCount minus one regression`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (_, rawDs) = createLedgerDataStore(dsScope)
            val faultDs = FaultInjectingDataStore(rawDs)
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            // Boot 1 at t = 1_000L: record E_1 (deadline = 961_000L, carryUsed = false)
            val storageBoot1 = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            synchronized(storageBoot1.coordinatorLock) {
                storageBoot1.recordTerminalLocked("E_1", IncomingFrameClassification.REAL)
            }
            assertEquals(LedgerStorageState.READY, storageBoot1.syncLedgerWithDataStore())

            // (b) Simulate crash before hydration edit commit on Boot 2 at t = 5_000L
            clock.set(elapsedMs = 5_000L, boots = 2)
            faultDs.throwOnUpdate = IOException("Simulated power loss / crash before atomic rename")
            val storageBoot2Crashed = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, storageBoot2Crashed.syncLedgerWithDataStore())

            // (a) & (b) Restart on Boot 2 at t = 8_000L with working disk: carry is granted (968_000L, carryUsed = true) and committed
            faultDs.throwOnUpdate = null
            clock.set(elapsedMs = 8_000L, boots = 2)
            val storageBoot2Committed = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            assertEquals(LedgerStorageState.READY, storageBoot2Committed.ensureHydrated())
            synchronized(storageBoot2Committed.coordinatorLock) {
                assertTrue(storageBoot2Committed.isTerminalLocked("E_1"))
                val entry = storageBoot2Committed.getRealEntryLocked("E_1")
                assertNotNull(entry)
                assertEquals(
                    DeadlineRecord(bootCount = 2, elapsedAtWriteMs = 8_000L, elapsedDeadlineMs = 968_000L, carryUsed = true),
                    entry!!.deadline
                )
            }

            // (c) Reboot to Boot 3 at t = 1_000L: E_1 expires immediately because carryUsed == true was committed
            clock.set(elapsedMs = 1_000L, boots = 3)
            val storageBoot3 = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            assertEquals(LedgerStorageState.READY, storageBoot3.ensureHydrated())
            synchronized(storageBoot3.coordinatorLock) {
                assertFalse(storageBoot3.isTerminalLocked("E_1"))
            }

            // (d) BOOT_COUNT == -1 with elapsedAtWriteMs = 50_000L, hydrated at nowElapsed = 10_000L (regression -> single carry)
            clock.set(elapsedMs = 50_000L, boots = -1)
            synchronized(storageBoot3.coordinatorLock) {
                storageBoot3.recordTerminalLocked("E_minus_one", IncomingFrameClassification.REAL)
            }
            assertEquals(LedgerStorageState.READY, storageBoot3.syncLedgerWithDataStore())

            clock.set(elapsedMs = 10_000L, boots = -1)
            val storageMinusOneReboot = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            assertEquals(LedgerStorageState.READY, storageMinusOneReboot.ensureHydrated())
            synchronized(storageMinusOneReboot.coordinatorLock) {
                val entry = storageMinusOneReboot.getRealEntryLocked("E_minus_one")
                assertNotNull(entry)
                assertEquals(
                    DeadlineRecord(bootCount = -1, elapsedAtWriteMs = 10_000L, elapsedDeadlineMs = 970_000L, carryUsed = true),
                    entry!!.deadline
                )
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T09_D4 four storage states settings DataStore isolation pending mutations and exception taxonomy`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (ledgerFile, rawLedgerDs) = createLedgerDataStore(dsScope, "quakealert_terminal_ledger.preferences_pb")
            val (_, settingsDs) = createLedgerDataStore(dsScope, "quakealert_app_settings.preferences_pb")
            val keyNotificationsEnabled = booleanPreferencesKey("notifications_enabled")
            val keyLanguage = stringPreferencesKey("language")

            // Seed settings DataStore
            settingsDs.edit { prefs ->
                prefs[keyNotificationsEnabled] = true
                prefs[keyLanguage] = "id"
            }

            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            // (a) Seed 2 valid lines (E_1, E_2) + 1 malformed line at elapsed = 1_000L
            val valid1 = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(1L, "E_1", IncomingFrameClassification.REAL, DeadlineRecord(1, 500L, 960_500L, false))
            )
            val valid2 = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(2L, "E_2", IncomingFrameClassification.TEST, DeadlineRecord(1, 500L, 960_500L, false))
            )
            rawLedgerDs.edit { prefs ->
                prefs[KEY_TERMINAL_ENTRIES_SET] = setOf(valid1, valid2, "MALFORMED_CORRUPT_LINE")
            }

            val faultDs = FaultInjectingDataStore(rawLedgerDs)
            var capturedNonFatal: Throwable? = null
            val storage = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                persistenceScope = dsScope,
                onNonFatalError = { _, t -> capturedNonFatal = t },
            )

            assertEquals(LedgerStorageState.DEGRADED_PARTIAL_CORRUPTION, storage.ensureHydrated())
            synchronized(storage.coordinatorLock) {
                assertTrue(storage.isTerminalLocked("E_1"))
                assertTrue(storage.isTerminalLocked("E_2"))
                // Unseen test alert rejected (D4 / L3)
                assertEquals(
                    TerminalDecision.REJECTED_DEGRADED_TEST_ALERT,
                    storage.evaluateAdmissionLocked("T_unseen", IncomingFrameClassification.TEST, ownsLiveSlot = false)
                )
                // Unseen real alert admitted (L4 fail-open for life safety)
                assertEquals(
                    TerminalDecision.PROCEED_NOT_TERMINAL,
                    storage.evaluateAdmissionLocked("R_unseen", IncomingFrameClassification.REAL, ownsLiveSlot = false)
                )
            }

            // Repair write at 10_000L does NOT prematurely clear DEGRADED_PARTIAL_CORRUPTION horizon (961_000L)
            clock.set(elapsedMs = 10_000L, boots = 1)
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("E_3", IncomingFrameClassification.REAL)
            }
            assertEquals(LedgerStorageState.DEGRADED_PARTIAL_CORRUPTION, storage.syncLedgerWithDataStore())

            // Advance to 961_001L: partial corruption horizon expires -> READY
            clock.set(elapsedMs = 961_001L, boots = 1)
            synchronized(storage.coordinatorLock) {
                assertEquals(LedgerStorageState.READY, storage.currentStorageStateLocked())
                assertEquals(
                    TerminalDecision.PROCEED_NOT_TERMINAL,
                    storage.evaluateAdmissionLocked("T_unseen_after_recovery", IncomingFrameClassification.TEST, ownsLiveSlot = false)
                )
            }

            // (b) Write garbage bytes to quakealert_terminal_ledger.preferences_pb and verify ReplaceFileCorruptionHandler + settings isolation
            val (corruptFile, corruptLedgerDs) = createLedgerDataStore(dsScope, "corrupt_terminal_ledger.preferences_pb")
            corruptFile.parentFile?.mkdirs()
            corruptFile.writeBytes(byteArrayOf(0xFF.toByte(), 0x00, 0x7F, 0x42, 0x13))

            clock.set(elapsedMs = 2_000L, boots = 1)
            val storageCorruptFile = TerminalLedgerStorage(
                dataStore = corruptLedgerDs,
                clock = clock,
                persistenceScope = dsScope,
            )
            assertEquals(LedgerStorageState.DEGRADED_FILE_CORRUPTION, storageCorruptFile.ensureHydrated())

            // Verify settings DataStore is completely intact
            val settingsSnapshot = settingsDs.data.first()
            assertEquals(true, settingsSnapshot[keyNotificationsEnabled])
            assertEquals("id", settingsSnapshot[keyLanguage])

            // Verify file corruption horizon expires after 960_000L -> READY
            clock.set(elapsedMs = 962_000L, boots = 1)
            synchronized(storageCorruptFile.coordinatorLock) {
                assertEquals(LedgerStorageState.READY, storageCorruptFile.currentStorageStateLocked())
            }

            // (c) Throw IOException on edit: assert DEGRADED_IO_ERROR and pendingPersistenceTombstones retained until next clean edit
            clock.set(elapsedMs = 1_000_000L, boots = 1)
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("E_pending_io", IncomingFrameClassification.REAL)
                assertEquals(1, storage.pendingPersistenceCountLocked())
            }
            faultDs.throwOnUpdate = IOException("Disk full")
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, storage.syncLedgerWithDataStore())
            synchronized(storage.coordinatorLock) {
                assertEquals(1, storage.pendingPersistenceCountLocked())
                assertTrue(storage.isTerminalLocked("E_pending_io"))
            }

            // Recover I/O: next sync commits E_pending_io, clears pending queue, and transitions to READY
            faultDs.throwOnUpdate = null
            assertEquals(LedgerStorageState.READY, storage.syncLedgerWithDataStore())
            synchronized(storage.coordinatorLock) {
                assertEquals(0, storage.pendingPersistenceCountLocked())
                assertTrue(storage.isTerminalLocked("E_pending_io"))
            }

            // (d) Verify CancellationException, AssertionError, and programming RuntimeExceptions rethrow uncaught,
            // while storage-layer SecurityException logs/notifies and enters DEGRADED_IO_ERROR
            faultDs.throwOnUpdate = CancellationException("Coroutine cancelled")
            try {
                storage.syncLedgerWithDataStore()
                fail("Expected CancellationException to be rethrown")
            } catch (_: CancellationException) {}

            faultDs.throwOnUpdate = AssertionError("Fatal invariant assertion")
            try {
                storage.syncLedgerWithDataStore()
                fail("Expected AssertionError to be rethrown")
            } catch (_: AssertionError) {}

            faultDs.throwOnUpdate = IllegalStateException("Programming defect: duplicate DataStore instance")
            try {
                storage.syncLedgerWithDataStore()
                fail("Expected programming IllegalStateException to be rethrown")
            } catch (_: IllegalStateException) {}
            synchronized(storage.coordinatorLock) {
                assertEquals(LedgerStorageState.READY, storage.currentStorageStateLocked())
            }

            // Verify internal programming RuntimeException inside reconciliation is rethrown uncaught and not converted to DEGRADED_IO_ERROR
            faultDs.throwOnUpdate = null
            var throwInsideReconcile = false
            val buggyClock = ClockSource {
                if (throwInsideReconcile) {
                    throw IllegalStateException("Internal programming defect inside reconcileDiskAndMemoryLocked")
                }
                clock.snapshot()
            }
            val storageWithBuggyClock = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = buggyClock,
                persistenceScope = dsScope,
            )
            throwInsideReconcile = true
            try {
                storageWithBuggyClock.syncLedgerWithDataStore()
                fail("Expected internal IllegalStateException inside reconciliation to be rethrown")
            } catch (_: IllegalStateException) {}
            throwInsideReconcile = false
            synchronized(storageWithBuggyClock.coordinatorLock) {
                assertEquals(LedgerStorageState.READY, storageWithBuggyClock.currentStorageStateLocked())
            }

            // Storage-layer SecurityException enters DEGRADED_IO_ERROR and reports to onNonFatalError
            faultDs.throwOnUpdate = SecurityException("Storage file access denied by OS")
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, storage.syncLedgerWithDataStore())
            assertTrue(capturedNonFatal is SecurityException)
            assertTrue(ledgerFile.exists())
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `late hydration after 500ms timeout enters DEGRADED_IO_ERROR and union-merges without evicting in-memory tombstones`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val dsScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val (_, rawDs) = createLedgerDataStore(dsScope, "late_hydration_ledger.preferences_pb")
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            // Seed disk with 3 real tombstones D_1 (deadline 961_000), D_2 (deadline 962_000), D_3 (deadline 963_000)
            val d1 = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(1L, "D_1", IncomingFrameClassification.REAL, DeadlineRecord(1, 1_000L, 961_000L, false))
            )
            val d2 = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(2L, "D_2", IncomingFrameClassification.REAL, DeadlineRecord(1, 2_000L, 962_000L, false))
            )
            val d3 = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(3L, "D_3", IncomingFrameClassification.REAL, DeadlineRecord(1, 3_000L, 963_000L, false))
            )
            rawDs.edit { prefs ->
                prefs[KEY_TERMINAL_ENTRIES_SET] = setOf(d1, d2, d3)
            }

            val slowGate = CompletableDeferred<Unit>()
            val faultDs = FaultInjectingDataStore(rawDs).apply {
                updateGate = slowGate
            }

            val storage = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                horizonMs = 960_000L,
                realCapacity = 3,
                testCapacity = 3,
                persistenceScope = dsScope,
            )

            clock.set(elapsedMs = 5_000L, boots = 1)
            var hydrateResult: LedgerStorageState? = null
            val callerJob = launch(testDispatcher) {
                hydrateResult = storage.ensureHydrated(timeoutMs = 500L)
            }

            advanceTimeBy(500L)
            runCurrent()
            callerJob.join()
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, hydrateResult)

            // Record 2 in-memory real tombstones M_1 and M_2 while hydration is still blocked
            clock.set(elapsedMs = 6_000L, boots = 1)
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("M_1", IncomingFrameClassification.REAL)
                storage.recordTerminalLocked("M_2", IncomingFrameClassification.REAL)
                assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, storage.currentStorageStateLocked())
            }

            // Unblock late hydration
            slowGate.complete(Unit)
            runCurrent()

            synchronized(storage.coordinatorLock) {
                assertEquals(LedgerStorageState.READY, storage.currentStorageStateLocked())
                // M_1 and M_2 must NOT be evicted; D_3 (newest disk entry) takes the 1 remaining slot
                assertEquals(3, storage.realPoolSizeLocked())
                assertTrue(storage.isTerminalLocked("M_1"))
                assertTrue(storage.isTerminalLocked("M_2"))
                assertTrue(storage.isTerminalLocked("D_3"))
                assertFalse(storage.isTerminalLocked("D_1"))
                assertFalse(storage.isTerminalLocked("D_2"))
                // D_1 and D_2 extended realPool saturation horizon to 962_000L
                assertTrue(storage.isRealSaturatedLocked())
                assertEquals(962_000L, storage.realSaturationDeadlineMsLocked())
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_CrossPool_DirectTestToRealPreservesCarryAndExpiresOnNextReboot`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (_, ds) = createLedgerDataStore(dsScope, "cross_pool_carry.preferences_pb")
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            // Boot 1: record E_1 as TEST
            val storageBoot1 = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            synchronized(storageBoot1.coordinatorLock) {
                storageBoot1.recordTerminalLocked("E_1", IncomingFrameClassification.TEST)
            }
            storageBoot1.syncLedgerWithDataStore()

            // Boot 2 at t = 5_000L: hydrate -> E_1 in testPool with carryUsed = true, deadline = 965_000L
            clock.set(elapsedMs = 5_000L, boots = 2)
            val storageBoot2 = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            storageBoot2.ensureHydrated()
            synchronized(storageBoot2.coordinatorLock) {
                val testEntry = storageBoot2.getTestEntryLocked("E_1")
                assertNotNull(testEntry)
                assertTrue(testEntry!!.deadline.carryUsed)
                assertEquals(965_000L, testEntry.deadline.elapsedDeadlineMs)
            }

            // Boot 2 at t = 10_000L: direct recordTerminalLocked("E_1", REAL)
            clock.set(elapsedMs = 10_000L, boots = 2)
            synchronized(storageBoot2.coordinatorLock) {
                storageBoot2.recordTerminalLocked("E_1", IncomingFrameClassification.REAL)
                assertFalse(storageBoot2.containsTestLocked("E_1"))
                val realEntry = storageBoot2.getRealEntryLocked("E_1")
                assertNotNull(realEntry)
                assertEquals(970_000L, realEntry!!.deadline.elapsedDeadlineMs)
                assertTrue("Direct TEST -> REAL must preserve carryUsed = true", realEntry.deadline.carryUsed)
            }
            storageBoot2.syncLedgerWithDataStore()

            // Boot 3 at t = 1_000L: E_1 must expire immediately because carryUsed stayed true
            clock.set(elapsedMs = 1_000L, boots = 3)
            val storageBoot3 = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            storageBoot3.ensureHydrated()
            synchronized(storageBoot3.coordinatorLock) {
                assertFalse(storageBoot3.isTerminalLocked("E_1"))
                assertFalse(storageBoot3.containsRealLocked("E_1"))
                assertFalse(storageBoot3.containsTestLocked("E_1"))
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_CrossPool_RealDominatesSubsequentTestAndMergesDiskMemoryConflict`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (_, ds) = createLedgerDataStore(dsScope, "cross_pool_dominance.preferences_pb")
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            // Part 1: REAL entry carried into Boot 2, then recordTerminalLocked("E_2", TEST) is called
            val storage1 = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("E_2", IncomingFrameClassification.REAL)
            }
            storage1.syncLedgerWithDataStore()

            clock.set(elapsedMs = 5_000L, boots = 2)
            val storage2 = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            storage2.ensureHydrated()

            clock.set(elapsedMs = 10_000L, boots = 2)
            synchronized(storage2.coordinatorLock) {
                storage2.recordTerminalLocked("E_2", IncomingFrameClassification.TEST)
                assertFalse("E_2 must not be placed in testPool when already REAL", storage2.containsTestLocked("E_2"))
                val realEntry = storage2.getRealEntryLocked("E_2")
                assertNotNull(realEntry)
                assertEquals(970_000L, realEntry!!.deadline.elapsedDeadlineMs)
                assertTrue(realEntry.deadline.carryUsed)
            }

            // Part 2: Disk has ("E_3", TEST, carryUsed = true, deadline = 980_000L) while pre-hydration memory has ("E_3", REAL, carryUsed = false, deadline = 970_000L)
            val (_, conflictDs) = createLedgerDataStore(dsScope, "cross_pool_conflict.preferences_pb")
            val diskLine = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(
                    orderIndex = 1L,
                    eventId = "E_3",
                    classification = IncomingFrameClassification.TEST,
                    deadline = DeadlineRecord(bootCount = 2, elapsedAtWriteMs = 20_000L, elapsedDeadlineMs = 980_000L, carryUsed = true),
                )
            )
            conflictDs.edit { prefs ->
                prefs[KEY_TERMINAL_ENTRIES_SET] = setOf(diskLine)
            }

            clock.set(elapsedMs = 10_000L, boots = 2)
            val storageConflict = TerminalLedgerStorage(dataStore = conflictDs, clock = clock, persistenceScope = dsScope)
            synchronized(storageConflict.coordinatorLock) {
                storageConflict.recordTerminalLocked("E_3", IncomingFrameClassification.REAL) // deadline 970_000L, carryUsed = false
            }
            storageConflict.ensureHydrated()

            synchronized(storageConflict.coordinatorLock) {
                assertFalse(storageConflict.containsTestLocked("E_3"))
                val mergedReal = storageConflict.getRealEntryLocked("E_3")
                assertNotNull(mergedReal)
                assertEquals(980_000L, mergedReal!!.deadline.elapsedDeadlineMs)
                assertTrue(mergedReal.deadline.carryUsed)
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_BootCountMinusOne_UpgradesToValidBootCountOnHydration`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (_, ds) = createLedgerDataStore(dsScope, "boot_upgrade.preferences_pb")
            val lineNonRegressed = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(
                    orderIndex = 1L,
                    eventId = "E_4",
                    classification = IncomingFrameClassification.REAL,
                    deadline = DeadlineRecord(bootCount = -1, elapsedAtWriteMs = 10_000L, elapsedDeadlineMs = 970_000L, carryUsed = false),
                )
            )
            val lineRegressed = TerminalLedgerSerializer.encodeEntry(
                PersistedTombstoneRecord(
                    orderIndex = 2L,
                    eventId = "E_5",
                    classification = IncomingFrameClassification.REAL,
                    deadline = DeadlineRecord(bootCount = -1, elapsedAtWriteMs = 50_000L, elapsedDeadlineMs = 1_010_000L, carryUsed = false),
                )
            )
            ds.edit { prefs ->
                prefs[KEY_TERMINAL_ENTRIES_SET] = setOf(lineNonRegressed, lineRegressed)
            }

            // Hydrate at bootCount = 4, elapsed = 20_000L:
            // E_4 (write 10_000 <= 20_000 < 970_000) upgrades to bootCount = 4 without consuming carry
            // E_5 (20_000 < write 50_000) detects regression and grants single carry on bootCount = 4
            val clock = FakeClock(elapsedRealtimeMs = 20_000L, bootCount = 4)
            val storage = TerminalLedgerStorage(dataStore = ds, clock = clock, persistenceScope = dsScope)
            storage.ensureHydrated()

            synchronized(storage.coordinatorLock) {
                val e4 = storage.getRealEntryLocked("E_4")!!.deadline
                assertEquals(4, e4.bootCount)
                assertEquals(970_000L, e4.elapsedDeadlineMs)
                assertFalse(e4.carryUsed)

                val e5 = storage.getRealEntryLocked("E_5")!!.deadline
                assertEquals(4, e5.bootCount)
                assertEquals(980_000L, e5.elapsedDeadlineMs)
                assertTrue(e5.carryUsed)
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_MultipleEvictions_MonotonicallyExtendAndPersistSatRecord`() = runTest {
        val dsScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val (_, ds) = createLedgerDataStore(dsScope, "sat_persistence.preferences_pb")
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            val storage1 = TerminalLedgerStorage(
                dataStore = ds,
                clock = clock,
                horizonMs = 960_000L,
                realCapacity = 2,
                testCapacity = 2,
                persistenceScope = dsScope,
            )

            // Insert E1 (1_000 -> 961_000), E2 (50_000 -> 1_010_000), E3 (30_000 -> 990_000)
            clock.set(elapsedMs = 1_000L, boots = 1)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("E1", IncomingFrameClassification.REAL)
            }
            clock.set(elapsedMs = 50_000L, boots = 1)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("E2", IncomingFrameClassification.REAL)
            }
            // Evict E1 (961_000), E2 (1_010_000), and E3 (990_000)
            clock.set(elapsedMs = 30_000L, boots = 1)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("E3", IncomingFrameClassification.REAL) // evicts E1 (961_000)
            }
            clock.set(elapsedMs = 60_000L, boots = 1)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("E4", IncomingFrameClassification.REAL) // evicts E2 (1_010_000)
                storage1.recordTerminalLocked("E5", IncomingFrameClassification.REAL) // evicts E3 (990_000)
                assertEquals(1_010_000L, storage1.realSaturationDeadlineMsLocked())
                assertEquals(3, storage1.evictedRealCountLocked())
            }
            storage1.syncLedgerWithDataStore()
            synchronized(storage1.coordinatorLock) {
                assertEquals("Evicted IDs must be pruned after commit confirms absence from persisted set", 0, storage1.evictedRealCountLocked())
            }

            // Re-hydrate into fresh storage instance
            val storage2 = TerminalLedgerStorage(
                dataStore = ds,
                clock = clock,
                horizonMs = 960_000L,
                realCapacity = 2,
                testCapacity = 2,
                persistenceScope = dsScope,
            )
            storage2.ensureHydrated()
            synchronized(storage2.coordinatorLock) {
                assertTrue(storage2.isRealSaturatedLocked())
                assertEquals(1_010_000L, storage2.realSaturationDeadlineMsLocked())
                assertFalse(storage2.isTerminalLocked("E1"))
                assertFalse(storage2.isTerminalLocked("E2"))
                assertFalse(storage2.isTerminalLocked("E3"))
                assertTrue(storage2.isTerminalLocked("E4"))
                assertTrue(storage2.isTerminalLocked("E5"))
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_EvictedIdLifecycle_RetainedOnFailedOrConcurrentCommitAndPrunedOnceConfirmedAbsent`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val dsScope = CoroutineScope(SupervisorJob() + testDispatcher)
        try {
            val (_, rawDs) = createLedgerDataStore(dsScope, "evicted_lifecycle.preferences_pb")
            val faultDs = FaultInjectingDataStore(rawDs)
            val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)

            val storage = TerminalLedgerStorage(
                dataStore = faultDs,
                clock = clock,
                horizonMs = 960_000L,
                realCapacity = 2,
                testCapacity = 2,
                persistenceScope = dsScope,
            )

            // 1. Seed E1 and E2 and commit to disk
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("E1", IncomingFrameClassification.REAL)
                storage.recordTerminalLocked("E2", IncomingFrameClassification.REAL)
            }
            assertEquals(LedgerStorageState.READY, storage.syncLedgerWithDataStore())

            // 2. Record E3, evicting E1 (which is currently on disk)
            clock.set(elapsedMs = 2_000L, boots = 1)
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("E3", IncomingFrameClassification.REAL)
                assertEquals(1, storage.evictedRealCountLocked())
            }

            // 3. Fail commit with IOException: E1 must remain in evictedRealIds to prevent resurrection from disk
            faultDs.throwOnUpdate = IOException("Disk write failed before atomic rename")
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, storage.syncLedgerWithDataStore())
            synchronized(storage.coordinatorLock) {
                assertEquals("Evicted ID E1 must be retained when commit fails", 1, storage.evictedRealCountLocked())
                assertFalse(storage.isTerminalLocked("E1"))
            }

            // 4. Concurrent eviction during in-flight commit:
            //    When reconcileDiskAndMemoryLocked finishes (E1 absent from snapshot, E2 & E3 present),
            //    concurrently record E4 under coordinatorLock to evict E2 before updateData returns.
            faultDs.throwOnUpdate = null
            val postTransformGate = CompletableDeferred<Unit>()
            faultDs.postTransformGate = postTransformGate
            var transformReached = false
            faultDs.onTransformCompleted = {
                transformReached = true
            }

            val syncJob = launch(testDispatcher) {
                storage.syncLedgerWithDataStore()
            }
            runCurrent()
            assertTrue("Expected reconcileDiskAndMemoryLocked transform to have run", transformReached)

            // While commit #1 (containing E2, E3) is suspended before finishing disk commit, evict E2 by recording E4
            clock.set(elapsedMs = 3_000L, boots = 1)
            synchronized(storage.coordinatorLock) {
                storage.recordTerminalLocked("E4", IncomingFrameClassification.REAL) // evicts E2 at seq > committedSeq
                assertEquals(2, storage.evictedRealCountLocked()) // both E1 and E2 tracked
            }

            // Complete commit #1: E1 (evicted before snapshot, absent from persisted set) is pruned,
            // while E2 (evicted concurrently after snapshot, still present in commit #1's disk write) is retained!
            faultDs.onTransformCompleted = null
            faultDs.postTransformGate = null
            postTransformGate.complete(Unit)
            syncJob.join()

            synchronized(storage.coordinatorLock) {
                assertEquals("Concurrently evicted E2 must remain tracked until next commit", 1, storage.evictedRealCountLocked())
                assertFalse(storage.isTerminalLocked("E1"))
                assertFalse(storage.isTerminalLocked("E2"))
                assertTrue(storage.isTerminalLocked("E3"))
                assertTrue(storage.isTerminalLocked("E4"))
            }

            // 5. Next sync commits {E3, E4}: E2 is not resurrected from commit #1's disk state, and is now pruned!
            assertEquals(LedgerStorageState.READY, storage.syncLedgerWithDataStore())
            synchronized(storage.coordinatorLock) {
                assertEquals("All evicted IDs must be pruned once confirmed absent on disk", 0, storage.evictedRealCountLocked())
                assertFalse(storage.isTerminalLocked("E1"))
                assertFalse(storage.isTerminalLocked("E2"))
                assertTrue(storage.isTerminalLocked("E3"))
                assertTrue(storage.isTerminalLocked("E4"))
            }
        } finally {
            dsScope.cancel()
        }
    }

    @Test
    fun `T_CallGraphLockOrder_CallingSyncOrHydrateWhileHoldingCoordinatorLockThrows`() = runTest {
        val NoOpDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flowOf(emptyPreferences())
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                transform(emptyPreferences())
        }
        val clock = FakeClock(1_000L, 1)
        val storage = TerminalLedgerStorage(dataStore = NoOpDataStore, clock = clock)

        try {
            synchronized(storage.coordinatorLock) {
                kotlinx.coroutines.runBlocking {
                    storage.syncLedgerWithDataStore()
                }
            }
            fail("Expected IllegalStateException when calling syncLedgerWithDataStore under coordinatorLock")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("coordinatorLock"))
        }

        try {
            synchronized(storage.coordinatorLock) {
                kotlinx.coroutines.runBlocking {
                    storage.ensureHydrated()
                }
            }
            fail("Expected IllegalStateException when calling ensureHydrated under coordinatorLock")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("coordinatorLock"))
        }
    }

    @Test
    fun `T_SystemMonotonicClock_NormalAndFallbackBehavior`() {
        val normalClock = SystemMonotonicClock(
            elapsedRealtimeProvider = { 123_456L },
            bootCountProvider = { 7 },
        )
        assertEquals(123_456L, normalClock.snapshot().elapsedRealtimeMs)
        assertEquals(7, normalClock.snapshot().bootCount)

        val negativeBootClock = SystemMonotonicClock(
            elapsedRealtimeProvider = { -50L },
            bootCountProvider = { -5 },
        )
        assertEquals(0L, negativeBootClock.snapshot().elapsedRealtimeMs)
        assertEquals(-1, negativeBootClock.snapshot().bootCount)

        val throwingBootClock = SystemMonotonicClock(
            elapsedRealtimeProvider = { 5_000L },
            bootCountProvider = { throw SecurityException("Settings.Global denied") },
        )
        assertEquals(5_000L, throwingBootClock.snapshot().elapsedRealtimeMs)
        assertEquals(-1, throwingBootClock.snapshot().bootCount)
    }
}
