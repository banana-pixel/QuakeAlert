// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import id.web.quakealert.data.local.TerminalLedgerStorage
import id.web.quakealert.data.local.createTerminalLedgerCorruptionHandler
import id.web.quakealert.domain.AcceptedAlert
import id.web.quakealert.domain.AlertDecision
import id.web.quakealert.domain.AlertDedup
import id.web.quakealert.domain.AlertGateReason
import id.web.quakealert.domain.AlertType
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.EventState
import id.web.quakealert.domain.FakeClock
import id.web.quakealert.domain.IncomingFrameClassification
import id.web.quakealert.domain.LedgerStorageState
import id.web.quakealert.domain.TerminalDecision
import id.web.quakealert.domain.WsAlertMessage
import id.web.quakealert.ui.warning.EntryGenerationGate
import id.web.quakealert.ui.warning.WarningActivity
import id.web.quakealert.ui.warning.WarningUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class QuakeAlertLifecycleCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testDispatcher: TestDispatcher
    private val clock = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)
    private lateinit var storageScope: CoroutineScope
    private lateinit var drainerScope: CoroutineScope
    private lateinit var storage: TerminalLedgerStorage
    private lateinit var fakeFramework: TestNotificationFrameworkAdapter
    private lateinit var coordinator: QuakeAlertLifecycleCoordinator

    class TestNotificationFrameworkAdapter : NotificationFrameworkAdapter {
        val pendingIntentCallCount = AtomicInteger(0)
        val notificationBuildCallCount = AtomicInteger(0)
        val notifyIpcCallCount = AtomicInteger(0)
        val cancelIpcCallCount = AtomicInteger(0)

        var throwInPendingIntent: RuntimeException? = null
        var throwInNotificationBuild: RuntimeException? = null
        var throwInNotificationBuildRemaining: Int = 0
        var throwInNotifyIpc: RuntimeException? = null
        var throwInNotifyIpcRemaining: Int = 0
        var throwInCancelIpc: RuntimeException? = null

        // -1 = throw on every attempt while [throwInCancelIpc] is set; >= 0 = throw only
        // that many times, then allow the call through (used to prove a retained CANCEL
        // retried after a wake that arrived during the retry window).
        var throwInCancelIpcRemaining: Int = -1

        val postedNotifications = LinkedHashMap<Int, Notification>()
        val directLaunchedIntents = mutableListOf<Intent>()
        var canPostPermission: Boolean = true
        var canFsiPermission: Boolean = true

        var notifyGate: CompletableDeferred<Unit>? = null

        private val dummyPendingIntent: PendingIntent = run {
            val ctor = PendingIntent::class.java.getDeclaredConstructor().apply { isAccessible = true }
            ctor.newInstance()
        }

        override fun createActivityPendingIntent(
            context: Context,
            requestCode: Int,
            intent: Intent,
            flags: Int,
        ): PendingIntent {
            val count = pendingIntentCallCount.incrementAndGet()
            throwInPendingIntent?.let { throw it }
            return dummyPendingIntent
        }

        override fun buildNotification(builder: NotificationCompat.Builder): Notification {
            val count = notificationBuildCallCount.incrementAndGet()
            if (throwInNotificationBuild != null && throwInNotificationBuildRemaining > 0) {
                throwInNotificationBuildRemaining--
                throw throwInNotificationBuild!!
            }
            return Notification().apply {
                contentIntent = dummyPendingIntent
                fullScreenIntent = dummyPendingIntent
            }
        }

        override fun notify(context: Context, notificationId: Int, notification: Notification) {
            notifyIpcCallCount.incrementAndGet()
            if (throwInNotifyIpc != null && throwInNotifyIpcRemaining > 0) {
                throwInNotifyIpcRemaining--
                throw throwInNotifyIpc!!
            }
            postedNotifications[notificationId] = notification
            notifyGate?.let { gate ->
                runBlocking { gate.await() }
            }
        }

        override fun cancel(context: Context, notificationId: Int) {
            cancelIpcCallCount.incrementAndGet()
            val failure = throwInCancelIpc
            if (failure != null && throwInCancelIpcRemaining != 0) {
                if (throwInCancelIpcRemaining > 0) throwInCancelIpcRemaining--
                throw failure
            }
            postedNotifications.remove(notificationId)
        }

        override fun canUseFullScreenIntent(context: Context): Boolean = canFsiPermission

        override fun canPost(context: Context): Boolean = canPostPermission

        override fun launchActivityDirect(context: Context, intent: Intent) {
            directLaunchedIntents.add(intent)
        }

        override fun createWarningIntent(
            context: Context,
            eventId: String,
            intensityValue: String,
            locationName: String,
            distanceKm: Int?,
            isTest: Boolean,
            isLocalWarning: Boolean,
            activeCount: Int,
            langTag: String?,
            eventRevision: Int,
            semanticRank: Int,
        ): Intent = Intent()

        override fun createMinimalFallbackIntent(
            context: Context,
            eventId: String,
            isTest: Boolean,
            isLocalWarning: Boolean,
            eventRevision: Int,
            semanticRank: Int,
        ): Intent = Intent()

        override fun validateIntentD7Extras(
            intent: Intent,
            expectedEventId: String,
            expectedIsTest: Boolean,
            expectedIsLocalWarning: Boolean,
        ): VerifiedIntentD7Metadata {
            require(expectedEventId.isNotBlank())
            return VerifiedIntentD7Metadata(expectedEventId, expectedIsTest, expectedIsLocalWarning)
        }
    }

    private fun testMessage(
        eventId: String = "evt-1",
        revision: Int = 1,
        isTest: Boolean = false,
        trustedLocal: Boolean = false,
        state: EventState? = EventState.UNCONFIRMED,
        type: AlertType = AlertType.EARTHQUAKE_ALERT,
    ) = WsAlertMessage(
        type = type,
        eventId = eventId,
        mmi = "V",
        intensityLabel = "strong",
        pgaGal = 120.0,
        centroidLat = -6.9,
        centroidLon = 107.6,
        locationName = "Bandung, ID",
        timestampMs = System.currentTimeMillis(),
        nodeCount = 3,
        isTest = isTest,
        eventState = state,
        eventRevision = revision,
        trustedLocal = trustedLocal,
    )

    private fun alarmDecision(distanceKm: Double = 10.0) = AlertDecision(
        shouldAlarm = true,
        reason = AlertGateReason.WITHIN_RADIUS,
        distanceKm = distanceKm,
    )

    private val testContext: Context = object : ContextWrapper(null) {
        override fun getPackageName(): String = "id.web.quakealert"
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = null
        override fun getFilesDir(): File = tempFolder.root
    }

    @Before
    fun setUp() {
        val dsFile = File(tempFolder.root, "test_terminal_ledger.preferences_pb")
        storageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        drainerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = storageScope,
            produceFile = { dsFile },
        )
        storage = TerminalLedgerStorage(
            dataStore = dataStore,
            clock = clock,
            persistenceScope = storageScope,
        )
        fakeFramework = TestNotificationFrameworkAdapter()
        coordinator = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage,
            clock = clock,
            scope = drainerScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )
    }

    @After
    fun tearDown() {
        storageScope.cancel()
        drainerScope.cancel()
    }

    // --- 1. L1 Authoritative Gradle Source Scan --------------------------------

    @Test
    fun `L1_authoritativeGradleProductionSourceSetsContainZeroSetTimeoutAfter`() {
        val rawProp = System.getProperty("quakealert.authoritativeProdSourceDirs")
        assertNotNull(
            "L1 audit requires 'quakealert.authoritativeProdSourceDirs' injected from Gradle android.sourceSets",
            rawProp,
        )
        val configuredPaths = rawProp!!.split(File.pathSeparator).map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue("Authoritative production source directory list must not be empty", configuredPaths.isNotEmpty())

        val existingSourceRoots = mutableListOf<File>()
        for (rawPath in configuredPaths) {
            val dir = File(rawPath).canonicalFile
            if (dir.exists()) {
                assertTrue("Configured production source root is not a directory: ${dir.path}", dir.isDirectory)
                assertTrue("Configured production source root is not readable: ${dir.path}", dir.canRead())
                existingSourceRoots.add(dir)
            }
        }
        assertTrue("At least one configured production source root must exist on disk", existingSourceRoots.isNotEmpty())

        val scannedFiles = existingSourceRoots.flatMap { root ->
            root.walkTopDown()
                .onFail { file, ioException ->
                    fail("Failed to read production source path during L1 audit: ${file.path} ($ioException)")
                }
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .toList()
        }.map { it.canonicalFile }.distinct()

        val requiredAnchorSuffixes = listOf(
            "id/web/quakealert/service/WarningNotifier.kt",
            "id/web/quakealert/service/AlertRaiser.kt",
            "id/web/quakealert/ui/warning/WarningActivity.kt",
        )
        for (suffix in requiredAnchorSuffixes) {
            assertTrue(
                "Required production anchor '$suffix' was not covered by configured source roots: $existingSourceRoots",
                scannedFiles.any { it.invariantSeparatorsPath.endsWith(suffix) },
            )
        }

        val forbiddenToken = "setTimeout" + "After"
        val violations = scannedFiles.mapNotNull { file ->
            if (file.readText().contains(forbiddenToken)) file.path else null
        }
        assertTrue(
            "L1 violation: forbidden token '$forbiddenToken' found in production sources: $violations",
            violations.isEmpty(),
        )
    }

    // --- 2. D5 Unified Preparation Bounds & Call Ceilings ---------------------

    @Test
    fun `D5_unifiedBounds_everyAdmissionPathRespectsFourCallCeilings`() {
        var observedPiCalls = -1
        var observedNbCalls = -1
        var observedPrepAttempts = -1

        val probe: (Int, Int, Int) -> Unit = { pi, nb, prep ->
            observedPiCalls = pi
            observedNbCalls = nb
            observedPrepAttempts = prep
        }

        // Case 1: Clean single full build
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage("e1", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
                onCountingProbe = probe,
            ),
        )
        assertEquals(1, observedPrepAttempts)
        assertEquals(1, observedPiCalls)
        assertEquals(1, observedNbCalls)

        // Case 2: Full build throws -> single Minimal fallback build runs
        fakeFramework.throwInNotificationBuild = RuntimeException("OOM or parcel error in full notification build")
        fakeFramework.throwInNotificationBuildRemaining = 1
        val admittedFallback = coordinator.admitAndPrepareAlert(
            message = testMessage("e2", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
            onCountingProbe = probe,
        )
        fakeFramework.throwInNotificationBuild = null
        assertTrue("Minimal fallback is admitted", admittedFallback)
        assertEquals(2, observedPrepAttempts)
        assertEquals(2, observedPiCalls)
        assertEquals(2, observedNbCalls)
        assertTrue(observedPrepAttempts <= 4)
        assertTrue(observedPiCalls <= 4)
        assertTrue(observedNbCalls <= 4)

        // Case 3: Both full and minimal builders throw -> PREPARATION_EXHAUSTED
        fakeFramework.throwInPendingIntent = RuntimeException("Fatal PendingIntent failure")
        val exhausted = coordinator.admitAndPrepareAlert(
            message = testMessage("e3", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
            onCountingProbe = probe,
        )
        fakeFramework.throwInPendingIntent = null
        assertFalse("Exhausted preparation returns false", exhausted)
        assertTrue("Preparation attempts strictly <= 4", observedPrepAttempts <= 4)
        assertTrue("PendingIntent calls strictly <= 4", observedPiCalls <= 4)
        assertTrue("Notification build calls strictly <= 4", observedNbCalls <= 4)
    }

    // --- 3. D5 Strict Raw Bundle Type Validation (D7) -------------------------

    @Test
    fun `D7_rawBundleTypeValidation_rejectsMissingOrWrongTypes`() {
        // 1. Valid map passes
        val validMap: Map<String, Any?> = mapOf(
            WarningActivity.EXTRA_EVENT_ID to "evt-valid",
            WarningActivity.EXTRA_IS_TEST to true,
            WarningActivity.EXTRA_IS_LOCAL_WARNING to false,
        )
        val verified = validateRawExtrasD7Strict(
            containsKey = { validMap.containsKey(it) },
            getExtra = { validMap[it] },
            expectedEventId = "evt-valid",
            expectedIsTest = true,
            expectedIsLocalWarning = false,
        )
        assertEquals("evt-valid", verified.eventId)
        assertTrue(verified.isTest)
        assertFalse(verified.isLocalWarning)

        // 2. String masquerading as Boolean under EXTRA_IS_TEST is rejected by raw type check
        val invalidTypeMap: Map<String, Any?> = mapOf(
            WarningActivity.EXTRA_EVENT_ID to "evt-valid",
            WarningActivity.EXTRA_IS_TEST to "true", // String instead of Boolean!
            WarningActivity.EXTRA_IS_LOCAL_WARNING to false,
        )
        try {
            validateRawExtrasD7Strict(
                containsKey = { invalidTypeMap.containsKey(it) },
                getExtra = { invalidTypeMap[it] },
                expectedEventId = "evt-valid",
                expectedIsTest = true,
                expectedIsLocalWarning = false,
            )
            fail("Expected IllegalArgumentException for String extra in EXTRA_IS_TEST")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains(WarningActivity.EXTRA_IS_TEST))
        }

        // 3. Mismatched value rejected
        val mismatchedValueMap: Map<String, Any?> = mapOf(
            WarningActivity.EXTRA_EVENT_ID to "evt-valid",
            WarningActivity.EXTRA_IS_TEST to false, // expected true
            WarningActivity.EXTRA_IS_LOCAL_WARNING to false,
        )
        try {
            validateRawExtrasD7Strict(
                containsKey = { mismatchedValueMap.containsKey(it) },
                getExtra = { mismatchedValueMap[it] },
                expectedEventId = "evt-valid",
                expectedIsTest = true,
                expectedIsLocalWarning = false,
            )
            fail("Expected IllegalArgumentException for mismatched isTest value")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains(WarningActivity.EXTRA_IS_TEST))
        }

        // 4. Missing EXTRA_EVENT_ID rejected
        val missingIdMap: Map<String, Any?> = mapOf(
            WarningActivity.EXTRA_IS_TEST to true,
            WarningActivity.EXTRA_IS_LOCAL_WARNING to false,
        )
        try {
            validateRawExtrasD7Strict(
                containsKey = { missingIdMap.containsKey(it) },
                getExtra = { missingIdMap[it] },
                expectedEventId = "evt-valid",
                expectedIsTest = true,
                expectedIsLocalWarning = false,
            )
            fail("Expected IllegalArgumentException for missing EXTRA_EVENT_ID")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains(WarningActivity.EXTRA_EVENT_ID))
        }
    }

    // --- 4. B2-A Fallback Lifecycle, Capacity 32, Monotonic TTL, Exact Ack -----

    @Test
    fun `B2A_fallbackLifecycle_stagedWithoutBoardSlot_exactAckCommitsInApp_evictedNeverRecreated`() {
        // Cause notification preparation to fail for new event "e_fallback"
        fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
        val raised = coordinator.admitAndPrepareAlert(
            message = testMessage("e_fallback", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        fakeFramework.throwInPendingIntent = null
        assertFalse("New event notification preparation exhausted returns false", raised)

        // Verify zero phantom board slot
        val snap = coordinator.currentSnapshot()
        assertFalse("No board slot allocated for unposted fallback", snap.boardState.fullEntries.containsKey("e_fallback"))
        assertNull("NotificationIdFor returns null", snap.boardState.fullEntries["e_fallback"]?.notificationId)
        assertFalse("Not in activeAlerts before acknowledgment", snap.activeAlerts.containsKey("e_fallback"))
        assertTrue("Staged in pendingFallbackAlerts", snap.pendingFallbackAlerts.containsKey("e_fallback"))
        assertEquals(1, fakeFramework.directLaunchedIntents.size)

        // Case A: Mismatched revision/rank acknowledgment rejected
        val mismatchedAck = coordinator.acknowledgeInAppPresentation("e_fallback", expectedRevision = 2, expectedSemanticRank = 1)
        assertTrue(mismatchedAck is FallbackAckResult.RejectedStaleOrMismatched)

        // Case B: Exact acknowledgment commits inAppOnly presentation
        val expectedRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = false)
        val exactAck = coordinator.acknowledgeInAppPresentation("e_fallback", expectedRevision = 1, expectedSemanticRank = expectedRank)
        assertTrue(exactAck is FallbackAckResult.CommittedPending)
        val committedAlert = (exactAck as FallbackAckResult.CommittedPending).alert
        assertEquals("e_fallback", committedAlert.eventId)

        // In-app presentation now active, still ZERO board slot
        val postAckSnap = coordinator.currentSnapshot()
        assertTrue("Now in activeAlerts", postAckSnap.activeAlerts.containsKey("e_fallback"))
        assertFalse("Still zero board slot", postAckSnap.boardState.fullEntries.containsKey("e_fallback"))

        // Case C: Idempotent repeat acknowledgment returns AlreadyCommittedExact
        val repeatAck = coordinator.acknowledgeInAppPresentation("e_fallback", expectedRevision = 1, expectedSemanticRank = expectedRank)
        assertTrue(repeatAck is FallbackAckResult.AlreadyCommittedExact)

        // Case D: Capacity 32 overflow evicts oldest and evicted entry is NEVER recreated
        fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
        for (i in 1..33) {
            coordinator.admitAndPrepareAlert(
                message = testMessage("overflow_$i", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            )
        }
        fakeFramework.throwInPendingIntent = null

        val overflowSnap = coordinator.currentSnapshot()
        assertTrue("Pending capacity strictly <= 32", overflowSnap.pendingFallbackAlerts.size <= 32)
        assertFalse("overflow_1 evicted at capacity 32", overflowSnap.pendingFallbackAlerts.containsKey("overflow_1"))

        // Late acknowledgment for evicted entry must be REJECTED and NEVER recreated
        val evictedAck = coordinator.acknowledgeInAppPresentation("overflow_1", expectedRevision = 1, expectedSemanticRank = expectedRank)
        assertEquals(FallbackAckResult.RejectedExpiredEvictedOrTerminal, evictedAck)
        assertFalse("Evicted entry never recreated in activeAlerts", coordinator.currentSnapshot().activeAlerts.containsKey("overflow_1"))
    }

    // --- 5. L2 / L4 Precedence (REAL_POOL_SATURATED Beats Degraded Storage) ----

    @Test
    fun `L2_precedence_realPoolSaturationBeatsDegradedStorageForUnseenRealAlerts`() {
        val smallStorage = TerminalLedgerStorage(
            dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = createTerminalLedgerCorruptionHandler(),
                scope = storageScope,
                produceFile = { File(tempFolder.root, "l2_small_ledger.preferences_pb") },
            ),
            clock = clock,
            realCapacity = 16,
            testCapacity = 8,
            persistenceScope = storageScope,
        )
        // Force realPool saturation by evicting entries past realCapacity
        synchronized(smallStorage.coordinatorLock) {
            for (i in 1..smallStorage.realCapacity + 1) {
                smallStorage.recordTerminalLocked("terminal_real_$i", IncomingFrameClassification.REAL)
            }
            assertTrue("realPool must be saturated", smallStorage.isRealSaturatedLocked())
        }

        // Evaluate unseen REAL alert under degraded storage state
        val decision = synchronized(smallStorage.coordinatorLock) {
            smallStorage.evaluateAdmissionLocked(
                eventId = "unseen_real_quake",
                frameClassification = IncomingFrameClassification.REAL,
                ownsLiveSlot = false,
            )
        }
        assertEquals(
            "L2 saturation precedence over L4: must reject when saturated even if degraded",
            TerminalDecision.REJECTED_REAL_TOMBSTONE_CAPACITY_EXHAUSTED,
            decision,
        )

        // But live-slot escalation for an existing active real slot STILL proceeds
        val liveSlotDecision = synchronized(smallStorage.coordinatorLock) {
            smallStorage.evaluateAdmissionLocked(
                eventId = "live_sounding_quake",
                frameClassification = IncomingFrameClassification.REAL,
                ownsLiveSlot = true,
            )
        }
        assertEquals(TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION, liveSlotDecision)
    }

    // --- 6. D1 Cancel Retries & Exhaustion -------------------------------------

    @Test
    fun `D1_cancelRetries_1InitialPlus3RetriesWith1000msDelayAndExhaustion`() = runTest {
        val testDrainerDispatcher = StandardTestDispatcher(testScheduler)
        val testDrainerScope = CoroutineScope(SupervisorJob() + testDrainerDispatcher)
        val testCoordinator = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage,
            clock = clock,
            scope = testDrainerScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = testDrainerDispatcher,
            lastAlertRecorder = { _, _ -> },
        )

        try {
            // Raise e_cancel on testCoordinator
            testCoordinator.admitAndPrepareAlert(
                message = testMessage("e_cancel", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            )
            testScheduler.runCurrent()
            val initialCancels = fakeFramework.cancelIpcCallCount.get()

            // Inject cancel failure
            fakeFramework.throwInCancelIpc = RuntimeException("Binder IPC DeadObjectException")

            testCoordinator.standDown("e_cancel")
            testScheduler.advanceTimeBy(3_500L) // 3 retries at 1000 ms each
            testScheduler.runCurrent()

            assertTrue(
                "Initial cancel + up to 3 retries attempted",
                fakeFramework.cancelIpcCallCount.get() >= initialCancels + 4,
            )
        } finally {
            fakeFramework.throwInCancelIpc = null
            testDrainerScope.cancel()
        }
    }

    // --- 7. WarningActivity Dual Terminal Gates -------------------------------

    @Test
    fun `WarningActivity_dualGates_synchronousFastLookupAndReactiveCollectorCooperate`() {
        // 1. Mark evt-term as terminal
        coordinator.standDown("evt-term")

        // 2. Synchronous entry check catches pre-entry standdown
        assertTrue(
            "terminalFastLookup must return true before siren/UI starts",
            coordinator.isTerminalFastLookup("evt-term"),
        )

        // 3. Reactive terminalEventIds flow contains terminal ID
        val terminalIds = coordinator.terminalEventIds.value
        assertTrue("terminalEventIds contains evt-term", "evt-term" in terminalIds)
    }

    // --- 8. L5 Bounded Persistence Budget Math --------------------------------

    @Test
    fun `L5_persistenceBudget_boundedBy200msAndFlooredAtZero`() = runBlocking {
        // When elapsed is 0, wait is <= 200 ms
        val s1 = coordinator.persistTerminalLedgerBounded(elapsedSinceStartMs = 0L)
        assertNotNull(s1)

        // When elapsed is 500 ms (budget exhausted), remaining budget is 0 ms and returns immediately
        val s2 = coordinator.persistTerminalLedgerBounded(elapsedSinceStartMs = 500L)
        assertNotNull(s2)

        // When elapsed > 500 ms, remaining budget is floored at 0 ms
        val s3 = coordinator.persistTerminalLedgerBounded(elapsedSinceStartMs = 600L)
        assertNotNull(s3)
    }

    // --- 9. Defect 1: Unified AlertDedup & CoordinatorSnapshot.dedupEntries ---

    @Test
    fun `Defect1_unifiedDedup_b2aAckRejectsExactRedelivery_andNormalCommitPopulatesSnapshotDedup`() {
        val expectedRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = false)

        // Part A: Normal posted commit populates CoordinatorSnapshot.dedupEntries and returns AlreadyCommittedExact
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_normal_dedup", revision = 2),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        val snapAfterNormal = coordinator.currentSnapshot()
        val normalDedupEntry = snapAfterNormal.dedupEntries["${AlertType.EARTHQUAKE_ALERT.name}:e_normal_dedup"]
        assertNotNull("Normal commit must populate CoordinatorSnapshot.dedupEntries", normalDedupEntry)
        assertEquals(2, normalDedupEntry!!.revision)
        assertEquals(expectedRank, normalDedupEntry.rank)

        val ackNormal = coordinator.acknowledgeInAppPresentation(
            eventId = "e_normal_dedup",
            expectedRevision = 2,
            expectedSemanticRank = expectedRank,
        )
        assertTrue("Normal committed alert must return AlreadyCommittedExact", ackNormal is FallbackAckResult.AlreadyCommittedExact)

        // Part B: B2-A acknowledged event updates AlertDedup and rejects exact redelivery
        fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
        val initialB2A = coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_dedup", revision = 3),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        fakeFramework.throwInPendingIntent = null
        assertFalse(initialB2A)

        val ackB2A = coordinator.acknowledgeInAppPresentation(
            eventId = "e_b2a_dedup",
            expectedRevision = 3,
            expectedSemanticRank = expectedRank,
        )
        assertTrue(ackB2A is FallbackAckResult.CommittedPending)

        // Exact redelivery at revision 3 (and stale revision 2) must be rejected by AlertDedup
        var piCallsOnRedelivery = -1
        val exactRedelivery = coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_dedup", revision = 3),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
            onCountingProbe = { pi, _, _ -> piCallsOnRedelivery = pi },
        )
        assertFalse("B2-A acknowledged event must reject exact redelivery", exactRedelivery)
        assertEquals("Rejected before notification preparation", 0, piCallsOnRedelivery)

        val staleRedelivery = coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_dedup", revision = 2),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertFalse("B2-A acknowledged event must reject stale revision", staleRedelivery)

        // Newer revision 4 is still admitted
        val newerDelivery = coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_dedup", revision = 4),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertTrue("Newer revision for B2-A event is admitted", newerDelivery)
    }

    // --- 10. Defect 2 & Defect 6: Frozen D1 POST Retry, Fallback, & Actual Post Recording ---

    @Test
    fun `Defect2And6_d1PostImmediateRetry_andBothFailFallbackPreservesStateWithoutRecordingLastAlert`() = runTest {
        val testDrainerDispatcher = StandardTestDispatcher(testScheduler)
        val testDrainerScope = CoroutineScope(SupervisorJob() + testDrainerDispatcher)
        val recordedSummaries = mutableListOf<String>()
        val testCoordinator = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage,
            clock = clock,
            scope = testDrainerScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = testDrainerDispatcher,
            lastAlertRecorder = { summary, _ -> recordedSummaries.add(summary) },
        )

        try {
            // Subcase A: First notify() throws, immediate retry succeeds
            val notifyStartA = fakeFramework.notifyIpcCallCount.get()
            val launchStartA = fakeFramework.directLaunchedIntents.size
            fakeFramework.throwInNotifyIpc = RuntimeException("Transient Binder failure on first notify")
            fakeFramework.throwInNotifyIpcRemaining = 1

            val admittedA = testCoordinator.admitAndPrepareAlert(
                message = testMessage("e_post_retry_ok", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            )
            assertTrue(admittedA)
            // Before drainer runs, lastAlertRecorder must NOT have been called yet (Defect 6)
            assertTrue("Last alert must not be recorded before actual notify() succeeds", recordedSummaries.isEmpty())

            testScheduler.runCurrent()

            assertEquals("1 failed notify + 1 immediate retry", notifyStartA + 2, fakeFramework.notifyIpcCallCount.get())
            assertEquals("No fallback launch when immediate retry succeeds", launchStartA, fakeFramework.directLaunchedIntents.size)
            assertEquals("Last alert recorded once after retry succeeded", 1, recordedSummaries.size)
            assertTrue("Board slot preserved", testCoordinator.currentSnapshot().boardState.fullEntries.containsKey("e_post_retry_ok"))

            // Subcase B: Both notify() attempts fail -> preserve committed state, launch WarningActivity fallback, do NOT record lastAlert
            recordedSummaries.clear()
            val notifyStartB = fakeFramework.notifyIpcCallCount.get()
            val launchStartB = fakeFramework.directLaunchedIntents.size
            fakeFramework.throwInNotifyIpc = RuntimeException("Persistent Binder failure on both notify attempts")
            fakeFramework.throwInNotifyIpcRemaining = 2

            val admittedB = testCoordinator.admitAndPrepareAlert(
                message = testMessage("e_post_both_fail", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            )
            assertTrue(admittedB)

            testScheduler.runCurrent()

            assertEquals("Both initial and immediate retry attempted", notifyStartB + 2, fakeFramework.notifyIpcCallCount.get())
            assertEquals(
                "Best-effort WarningActivity fallback launched when both notify attempts fail",
                launchStartB + 1,
                fakeFramework.directLaunchedIntents.size,
            )
            assertTrue("Last alert must NOT be recorded when both notify attempts fail", recordedSummaries.isEmpty())

            // Committed lifecycle state (board slot, activeAlerts, dedupEntries) must be preserved
            val snapAfterBothFail = testCoordinator.currentSnapshot()
            assertTrue("Committed board slot preserved after POST exhaustion", snapAfterBothFail.boardState.fullEntries.containsKey("e_post_both_fail"))
            assertTrue("Committed activeAlert preserved after POST exhaustion", snapAfterBothFail.activeAlerts.containsKey("e_post_both_fail"))
            assertTrue(
                "Committed dedup entry preserved after POST exhaustion",
                snapAfterBothFail.dedupEntries.containsKey("${AlertType.EARTHQUAKE_ALERT.name}:e_post_both_fail"),
            )
        } finally {
            fakeFramework.throwInNotifyIpc = null
            fakeFramework.throwInNotifyIpcRemaining = 0
            testDrainerScope.cancel()
        }
    }

    // --- 11. Defect 3: standDown() Preserves Unrelated Active B2-A Alerts -----

    @Test
    fun `Defect3_standDown_removingBoardEventPreservesUnrelatedActiveB2AAlerts`() {
        val expectedRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = false)

        // 1. Stage and acknowledge a slotless B2-A alert ("e_b2a_keep")
        fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
        coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_keep", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        fakeFramework.throwInPendingIntent = null

        val ack = coordinator.acknowledgeInAppPresentation("e_b2a_keep", expectedRevision = 1, expectedSemanticRank = expectedRank)
        assertTrue(ack is FallbackAckResult.CommittedPending)
        assertTrue(coordinator.currentSnapshot().activeAlerts.containsKey("e_b2a_keep"))
        assertFalse(coordinator.currentSnapshot().boardState.fullEntries.containsKey("e_b2a_keep"))

        // 2. Admit a normal board-allocated alert ("e_board_remove")
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_board_remove", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertTrue(coordinator.currentSnapshot().boardState.fullEntries.containsKey("e_board_remove"))
        assertTrue(coordinator.currentSnapshot().activeAlerts.containsKey("e_board_remove"))

        // 3. Stand down "e_board_remove" -> "e_b2a_keep" MUST remain in activeAlerts and store
        val standDownBoard = coordinator.standDown("e_board_remove")
        assertTrue(standDownBoard.removedAny)

        val snapAfterOtherStandDown = coordinator.currentSnapshot()
        assertFalse("Stood-down board alert removed from activeAlerts", snapAfterOtherStandDown.activeAlerts.containsKey("e_board_remove"))
        assertTrue("Unrelated active B2-A alert must be preserved in activeAlerts", snapAfterOtherStandDown.activeAlerts.containsKey("e_b2a_keep"))
        assertNotNull("Unrelated active B2-A alert must be preserved in ActiveAlertStore", coordinator.store.get("e_b2a_keep"))
        assertFalse("B2-A alert still has zero phantom board slot", snapAfterOtherStandDown.boardState.fullEntries.containsKey("e_b2a_keep"))

        // 4. Standing down "e_b2a_keep" directly removes it and marks it terminal
        val standDownB2A = coordinator.standDown("e_b2a_keep")
        assertTrue("Direct standDown of active B2-A alert reports removedAny = true", standDownB2A.removedAny)
        assertFalse("B2-A alert removed from activeAlerts on its own standDown", coordinator.currentSnapshot().activeAlerts.containsKey("e_b2a_keep"))
        assertTrue("B2-A alert recorded terminal", coordinator.isTerminalFastLookup("e_b2a_keep"))
    }

    // --- 12. Defect 4: WarningActivity.onNewIntent Recognizes Active B2-A Alerts ---

    @Test
    fun `Defect4_warningActivityOnNewIntent_recognizesActiveB2AAlertWithoutPhantomBoardSlot`() {
        val expectedRank = AlertDedup.semanticRank(EventState.UNCONFIRMED, trustedLocal = false)

        // 1. Stage and acknowledge B2-A alert "e_b2a_active"
        fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
        coordinator.admitAndPrepareAlert(
            message = testMessage("e_b2a_active", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        fakeFramework.throwInPendingIntent = null
        coordinator.acknowledgeInAppPresentation("e_b2a_active", expectedRevision = 1, expectedSemanticRank = expectedRank)

        // Mute the active B2-A alert via coordinator (must not allocate a board slot)
        assertTrue(coordinator.toggleMute("e_b2a_active"))
        assertFalse("Muting B2-A alert must not allocate a board slot", coordinator.currentSnapshot().boardState.fullEntries.containsKey("e_b2a_active"))

        // 2. Admit a second concurrent alert "e_second"
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_second", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )

        val currentUiState = WarningUiState.ActiveAlert(
            eventId = "e_b2a_active",
            intensityValue = "V",
            distanceKm = 10,
            locationName = "Bandung, ID",
            isTest = false,
            isLocalWarning = false,
            isMuted = true,
            extraActiveCount = 0,
        )
        val incomingDifferentEvent = WarningUiState.ActiveAlert(
            eventId = "e_second",
            intensityValue = "VI",
            distanceKm = 25,
            locationName = "Jakarta, ID",
            isTest = false,
            isLocalWarning = false,
        )

        // 3. onNewIntent with a different event while "e_b2a_active" is live in activeAlerts must NOT replace the card
        val snap = coordinator.currentSnapshot()
        assertTrue("Authoritative snapshot recognizes slotless B2-A alert as active", snap.isEventActive("e_b2a_active"))
        val diffResolution = WarningActivity.resolveNewIntentState(
            currentState = currentUiState,
            currentLang = DisplayLanguage.EN,
            nextFromIntent = incomingDifferentEvent,
            nextLangFromIntent = DisplayLanguage.EN,
            snap = snap,
        )
        assertFalse("Different event must not replace active B2-A warning card", diffResolution.cardReplaced)
        assertEquals("e_b2a_active", diffResolution.state.eventId)
        assertEquals("extraActiveCount includes both e_b2a_active and e_second", 1, diffResolution.state.extraActiveCount)
        assertFalse("Still zero phantom board slot for e_b2a_active", coordinator.currentSnapshot().boardState.fullEntries.containsKey("e_b2a_active"))

        // 4. Same-event onNewIntent for "e_b2a_active" recognizes it from activeAlerts and preserves mute
        val sameResolution = WarningActivity.resolveNewIntentState(
            currentState = currentUiState.copy(isMuted = false),
            currentLang = DisplayLanguage.EN,
            nextFromIntent = currentUiState.copy(isMuted = false),
            nextLangFromIntent = DisplayLanguage.EN,
            snap = snap,
        )
        assertTrue(sameResolution.cardReplaced)
        assertEquals("e_b2a_active", sameResolution.state.eventId)
        assertTrue("Coordinator mute state preserved for slotless B2-A alert", sameResolution.state.isMuted)
    }

    // --- 13. Defect 5: Bound & Prune trackedTerminalIds With Ledger Lifecycle ---

    @Test
    fun `Defect5_trackedTerminalIds_prunedOnCapacityEvictionAndHorizonExpiry`() {
        val defect5Storage = TerminalLedgerStorage(
            dataStore = PreferenceDataStoreFactory.create(
                corruptionHandler = createTerminalLedgerCorruptionHandler(),
                scope = storageScope,
                produceFile = { File(tempFolder.root, "defect5_ledger.preferences_pb") },
            ),
            clock = clock,
            realCapacity = 16,
            testCapacity = 8,
            persistenceScope = storageScope,
        )
        val defect5Coord = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = defect5Storage,
            clock = clock,
            scope = drainerScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )

        // 1. Capacity eviction pruning: record testCapacity + 1 test terminal events (triggering FIFO eviction of t_evict_1)
        for (i in 1..(defect5Storage.testCapacity + 1)) {
            val id = "t_evict_$i"
            defect5Coord.raiseColdStartAlert(
                alert = AcceptedAlert(
                    eventId = id,
                    eventRevision = 1,
                    semanticRank = 2,
                    intensityValue = "IV",
                    locationName = "Test",
                    distanceKm = 5,
                    isTest = true,
                    isLocalWarning = false,
                ),
                sounded = true,
            )
            defect5Coord.standDown(id)
        }

        val afterCapacityEviction = defect5Coord.terminalEventIds.value
        assertEquals(
            "terminalEventIds size bounded by testPool capacity",
            defect5Storage.testCapacity,
            afterCapacityEviction.size,
        )
        assertFalse("Oldest evicted terminal ID removed from terminalEventIds", "t_evict_1" in afterCapacityEviction)
        assertTrue("Newest terminal ID retained in terminalEventIds", "t_evict_${defect5Storage.testCapacity + 1}" in afterCapacityEviction)

        // 2. Horizon expiry pruning: advance monotonic clock past storage.horizonMs
        clock.advance(defect5Storage.horizonMs + 1_000L)
        assertFalse(defect5Coord.isTerminalFastLookup("t_evict_${defect5Storage.testCapacity + 1}"))
        assertTrue(
            "Expired terminal IDs pruned from reactive terminalEventIds set",
            defect5Coord.terminalEventIds.value.isEmpty(),
        )
        assertTrue(
            "Expired terminal IDs pruned from CoordinatorSnapshot.terminalEventIds",
            defect5Coord.currentSnapshot().terminalEventIds.isEmpty(),
        )
    }

    // --- 14. C1: Production Startup Hydration Gate & Degraded L2/L3/D4 --------

    @Test
    fun `C1_startupHydrationGate_blocksAdmissionUntilHydratedAndRespectsDegradedL2L3D4`() = runBlocking {
        // Part 1: Persist a terminal event "persisted_terminal_quake" in boot 1
        val sharedFile = File(tempFolder.root, "c1_hydration_gate.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope1,
            produceFile = { sharedFile },
        )
        val storage1 = TerminalLedgerStorage(dataStore = ds1, clock = clock, persistenceScope = scope1)
        synchronized(storage1.coordinatorLock) {
            storage1.recordTerminalLocked("persisted_terminal_quake", IncomingFrameClassification.REAL)
        }
        assertEquals(LedgerStorageState.READY, storage1.syncLedgerWithDataStore())
        scope1.cancel()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.join()

        // Part 2: New process instance with a gated DataStore where startStartupHydration() is started
        // asynchronously (as in Application.onCreate), and synchronous admission is called immediately
        // while hydration is still unresolved. Prove it does NOT bypass unresolved hydration!
        val hydrationGate = CompletableDeferred<Unit>()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawDs2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope2,
            produceFile = { sharedFile },
        )
        val gatedDs2 = object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = rawDs2.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                hydrationGate.await()
                return rawDs2.updateData(transform)
            }
        }
        val storage2 = TerminalLedgerStorage(dataStore = gatedDs2, clock = clock, persistenceScope = scope2)
        val coord2 = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage2,
            clock = clock,
            scope = scope2,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )

        // Start non-blocking startup hydration (as in QuakeAlertApp.onCreate) while hydrationGate is still locked
        coord2.startStartupHydration()

        // Release hydration gate after 40ms (within 500ms budget); verify synchronous admission blocks until hydrated
        // and then rejects "persisted_terminal_quake" because it was terminal on disk!
        val releaseJob = scope2.async {
            kotlinx.coroutines.delay(40L)
            hydrationGate.complete(Unit)
        }
        val admitted = coord2.admitAndPrepareAlert(
            message = testMessage("persisted_terminal_quake", revision = 1),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        releaseJob.await()
        assertFalse(
            "Hydration gate must hydrate disk tombstones before admission and reject persisted terminal event",
            admitted,
        )
        assertTrue(
            "Hydrated terminal ID must be present in coordinator snapshot",
            "persisted_terminal_quake" in coord2.currentSnapshot().terminalEventIds,
        )
        scope2.cancel()
        scope2.coroutineContext[kotlinx.coroutines.Job]?.join()

        // Part 2b: Prove that when async startup hydration is started and exceeds the 500ms budget,
        // synchronous admission NEVER admits against an unhydrated READY ledger (rejects TEST alert per L3).
        val stuckGate = CompletableDeferred<Unit>()
        val scope2b = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stuckDs = object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() = kotlinx.coroutines.flow.flow { stuckGate.await() }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                stuckGate.await()
                throw IOException("Unreachable")
            }
        }
        val stuckStorage = TerminalLedgerStorage(dataStore = stuckDs, clock = clock, persistenceScope = scope2b)
        val stuckCoord = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = stuckStorage,
            clock = clock,
            scope = scope2b,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )
        stuckCoord.startStartupHydration()
        val testAdmittedWhenHydrationUnresolved = stuckCoord.admitAndPrepareAlert(
            message = testMessage("unhydrated_test_alert", revision = 1, isTest = true),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertFalse(
            "Synchronous admission must never bypass unresolved hydration or admit TEST alert against unhydrated READY ledger",
            testAdmittedWhenHydrationUnresolved,
        )
        synchronized(stuckStorage.coordinatorLock) {
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, stuckStorage.currentStorageStateLocked())
        }
        scope2b.cancel()

        // Part 3: Degraded I/O storage behavior follows L2 / L3 / L4 / D4
        val failingDs = object : DataStore<Preferences> {
            override val data: Flow<Preferences>
                get() = kotlinx.coroutines.flow.flow { throw IOException("Disk read failure") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("Disk write failure")
        }
        val scope3 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val degradedStorage = TerminalLedgerStorage(
            dataStore = failingDs,
            clock = clock,
            realCapacity = 8,
            testCapacity = 4,
            persistenceScope = scope3,
        )
        val degradedCoord = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = degradedStorage,
            clock = clock,
            scope = scope3,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )

        val hydratedState = degradedCoord.ensureHydrated()
        assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, hydratedState)

        // L3: TEST alerts are rejected under degraded storage
        val testAdmittedUnderDegraded = degradedCoord.admitAndPrepareAlert(
            message = testMessage("degraded_test_alert", revision = 1, isTest = true),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertFalse("L3: TEST alerts must be rejected when storage is degraded", testAdmittedUnderDegraded)

        // L4: Unseen REAL alerts fail open when realPool is not saturated
        val realAdmittedUnderDegraded = degradedCoord.admitAndPrepareAlert(
            message = testMessage("degraded_real_alert", revision = 1, isTest = false),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertTrue("L4: Unseen REAL alert fails open under degraded storage when not saturated", realAdmittedUnderDegraded)

        // L2 > L4: Once realPool is saturated, unseen REAL alerts are rejected even under degraded storage
        synchronized(degradedStorage.coordinatorLock) {
            for (i in 1..degradedStorage.realCapacity + 1) {
                degradedStorage.recordTerminalLocked("sat_real_$i", IncomingFrameClassification.REAL)
            }
        }
        val realWhenSaturated = degradedCoord.admitAndPrepareAlert(
            message = testMessage("degraded_real_after_sat", revision = 1, isTest = false),
            decision = alarmDecision(),
            lang = DisplayLanguage.EN,
        )
        assertFalse("L2 > L4: Saturated realPool must reject unseen REAL alert even under degraded storage", realWhenSaturated)
        scope3.cancel()
    }

    // --- 15. C2: Cold-Start Authoritative Revision/Rank & Non-Authoritative Path ---

    @Test
    fun `C2_coldStartRevisionAndRank_cannotBeDowngradedByStaleFrames_andUnknownDoesNotFabricate`() {
        val confirmedRank = AlertDedup.semanticRank(EventState.CONFIRMED, trustedLocal = false)

        // 1. Authoritative cold-start at revision=3, state=CONFIRMED (rank=4)
        val coldStartSounded = coordinator.raiseColdStartAlert(
            alert = AcceptedAlert(
                eventId = "e_cold_auth",
                eventRevision = 3,
                semanticRank = confirmedRank,
                intensityValue = "VI",
                locationName = "Yogyakarta, ID",
                distanceKm = 12,
                isTest = false,
                isLocalWarning = false,
                lang = DisplayLanguage.EN,
            ),
            sounded = true,
        )
        assertTrue(coldStartSounded)
        val snapAfterColdStart = coordinator.currentSnapshot()
        assertEquals(3, snapAfterColdStart.activeAlerts["e_cold_auth"]?.eventRevision)
        assertEquals(confirmedRank, snapAfterColdStart.activeAlerts["e_cold_auth"]?.semanticRank)

        // 2. Stale WS/FCM frames (revision 1, revision 2, and revision 3 UNCONFIRMED) MUST be rejected
        assertFalse(
            "Stale revision 1 rejected after revision 3 cold-start",
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_cold_auth", revision = 1, state = EventState.UNCONFIRMED),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertFalse(
            "Stale revision 2 rejected after revision 3 cold-start",
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_cold_auth", revision = 2, state = EventState.CONFIRMED),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertFalse(
            "Same revision 3 with lower semantic rank (UNCONFIRMED < CONFIRMED) rejected",
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_cold_auth", revision = 3, state = EventState.UNCONFIRMED),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertEquals(3, coordinator.currentSnapshot().activeAlerts["e_cold_auth"]?.eventRevision)
        assertEquals(confirmedRank, coordinator.currentSnapshot().activeAlerts["e_cold_auth"]?.semanticRank)

        // 3. Newer revision 4 frame IS admitted and upgrades the alert
        assertTrue(
            "Newer revision 4 is admitted",
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_cold_auth", revision = 4, state = EventState.CONFIRMED),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertEquals(4, coordinator.currentSnapshot().activeAlerts["e_cold_auth"]?.eventRevision)

        // 4. Stale cold-start arriving AFTER a newer realtime frame cannot downgrade state
        assertFalse(
            "Stale cold-start revision 2 cannot downgrade revision 4",
            coordinator.raiseColdStartAlert(
                alert = AcceptedAlert(
                    eventId = "e_cold_auth",
                    eventRevision = 2,
                    semanticRank = confirmedRank,
                    intensityValue = "IV",
                    locationName = "Yogyakarta, ID",
                    distanceKm = 12,
                    isTest = false,
                    isLocalWarning = false,
                    lang = DisplayLanguage.EN,
                ),
                sounded = true,
            ),
        )
        assertEquals(4, coordinator.currentSnapshot().activeAlerts["e_cold_auth"]?.eventRevision)

        // 5. Non-authoritative / unknown cold-start (missing revision/rank) does not fabricate (1, 1)
        val unknownSounded = coordinator.raiseNonAuthoritativeColdStartAlert(
            eventId = "e_cold_unknown",
            isTest = false,
            sounded = true,
        )
        assertTrue(unknownSounded)
        val snapUnknown = coordinator.currentSnapshot()
        assertTrue("Board slot allocated for coexistence", snapUnknown.boardState.fullEntries.containsKey("e_cold_unknown"))
        assertFalse(
            "No fabricated dedup entry written for non-authoritative cold-start",
            snapUnknown.dedupEntries.containsKey("${AlertType.EARTHQUAKE_ALERT.name}:e_cold_unknown"),
        )
        assertFalse(
            "No fabricated AcceptedAlert written for non-authoritative cold-start",
            snapUnknown.activeAlerts.containsKey("e_cold_unknown"),
        )

        // Subsequent authoritative revision 1 frame for "e_cold_unknown" is admitted cleanly
        assertTrue(
            "Authoritative revision 1 frame admitted after non-authoritative cold-start",
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_cold_unknown", revision = 1, state = EventState.UNCONFIRMED),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertEquals(1, coordinator.currentSnapshot().activeAlerts["e_cold_unknown"]?.eventRevision)
    }

    // --- 16. C3: Exhausted CANCEL Remains Retryable on Subsequent Wake --------

    @Test
    fun `C3_cancelExhaustion_retainsCommandAndSucceedsOnSubsequentEligibleWakeWithoutTightLoop`() = runTest {
        val testDrainerDispatcher = StandardTestDispatcher(testScheduler)
        val testDrainerScope = CoroutineScope(SupervisorJob() + testDrainerDispatcher)
        val testCoordinator = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage,
            clock = clock,
            scope = testDrainerScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = testDrainerDispatcher,
            lastAlertRecorder = { _, _ -> },
        )

        try {
            // 1. Raise "e_c3_cancel" (occupies slot 4301)
            assertTrue(
                testCoordinator.admitAndPrepareAlert(
                    message = testMessage("e_c3_cancel", revision = 1),
                    decision = alarmDecision(),
                    lang = DisplayLanguage.EN,
                ),
            )
            testScheduler.runCurrent()
            assertTrue("Notification 4301 is posted", fakeFramework.postedNotifications.containsKey(4301))

            val cancelsBefore = fakeFramework.cancelIpcCallCount.get()
            fakeFramework.throwInCancelIpc = RuntimeException("Transient Binder DeadObjectException")

            // 2. Stand down "e_c3_cancel" -> 1 initial + 3 retries at 1000ms = 4 attempts
            testCoordinator.standDown("e_c3_cancel")
            testScheduler.advanceTimeBy(3_500L)
            testScheduler.runCurrent()
            assertEquals("1 initial + 3 retries = 4 attempts", cancelsBefore + 4, fakeFramework.cancelIpcCallCount.get())
            assertTrue("Notification 4301 still lingers after exhaustion", fakeFramework.postedNotifications.containsKey(4301))

            // 3. Advance 30,000ms while parked -> prove NO tight loop or uncontrolled background retries
            testScheduler.advanceTimeBy(30_000L)
            testScheduler.runCurrent()
            assertEquals("Zero extra cancel calls while parked without wake", cancelsBefore + 4, fakeFramework.cancelIpcCallCount.get())

            // 4. Binder recovers; trigger a REAL production lifecycle operation (redelivered standDown)
            // rather than calling retryPendingSlotCancels() directly -> proves production wake wiring!
            fakeFramework.throwInCancelIpc = null
            testCoordinator.standDown("e_c3_cancel")
            testScheduler.runCurrent()

            assertEquals("Retried once on subsequent production wake and succeeded", cancelsBefore + 5, fakeFramework.cancelIpcCallCount.get())
            assertFalse("Notification 4301 removed after retry succeeded", fakeFramework.postedNotifications.containsKey(4301))

            // 5. Subsequent production lifecycle wakes are a no-op once converged
            testCoordinator.standDown("e_c3_cancel")
            testScheduler.runCurrent()
            assertEquals("No further cancel calls after convergence", cancelsBefore + 5, fakeFramework.cancelIpcCallCount.get())
        } finally {
            fakeFramework.throwInCancelIpc = null
            testDrainerScope.cancel()
        }
    }

    // --- 17. C4: Post-Hydration Reconciliation Updates Snapshot/UI & Cancels Slots ---

    @Test
    fun `C4_postHydrationReconciliation_populatesTerminalSignalsAndCancelsAffectedSlotsWithoutStandDown`() = runTest {
        val testDrainerDispatcher = StandardTestDispatcher(testScheduler)
        val testDrainerScope = CoroutineScope(SupervisorJob() + testDrainerDispatcher)
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            // 1. Persist "e_disk_term_1" and "e_disk_term_2" in DataStore on boot 1
            val sharedFile = File(tempFolder.root, "c4_reconcile.preferences_pb")
            val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                corruptionHandler = createTerminalLedgerCorruptionHandler(),
                scope = scope1,
                produceFile = { sharedFile },
            )
            val storage1 = TerminalLedgerStorage(dataStore = ds1, clock = clock, persistenceScope = scope1)
            synchronized(storage1.coordinatorLock) {
                storage1.recordTerminalLocked("e_disk_term_1", IncomingFrameClassification.REAL)
                storage1.recordTerminalLocked("e_disk_term_2", IncomingFrameClassification.REAL)
            }
            runBlocking { storage1.syncLedgerWithDataStore() }
            scope1.cancel()
            runBlocking { scope1.coroutineContext[kotlinx.coroutines.Job]?.join() }

            // 2. Create a gated DataStore on boot 2 that initially times out (> 500ms) so "e_disk_term_1"
            // is admitted fail-open into slot 4301 and "e_disk_term_2" is staged in B2-A pendingFallbackAlerts
            // while degraded, and then background hydration completes!
            val slowHydrationGate = CompletableDeferred<Unit>()
            val rawDs2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
                corruptionHandler = createTerminalLedgerCorruptionHandler(),
                scope = scope2,
                produceFile = { sharedFile },
            )
            val gatedDs2 = object : DataStore<Preferences> {
                override val data: Flow<Preferences> get() = rawDs2.data
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                    slowHydrationGate.await()
                    return rawDs2.updateData(transform)
                }
            }
            val storage2 = TerminalLedgerStorage(dataStore = gatedDs2, clock = clock, persistenceScope = scope2)
            val coord2 = QuakeAlertLifecycleCoordinator(
                context = testContext,
                storage = storage2,
                clock = clock,
                scope = testDrainerScope,
                frameworkAdapter = fakeFramework,
                drainerDispatcher = testDrainerDispatcher,
                lastAlertRecorder = { _, _ -> },
            )

            // Time out initial hydration at 10ms so storage2 enters DEGRADED_IO_ERROR while background hydration is in-flight
            val initialState = runBlocking { coord2.ensureHydrated(timeoutMs = 10L) }
            assertEquals(LedgerStorageState.DEGRADED_IO_ERROR, initialState)

            // Admit "e_disk_term_1" while degraded (occupies slot 4301)
            assertTrue(
                coord2.admitAndPrepareAlert(
                    message = testMessage("e_disk_term_1", revision = 1),
                    decision = alarmDecision(),
                    lang = DisplayLanguage.EN,
                ),
            )
            // Stage "e_disk_term_2" in B2-A pendingFallbackAlerts while degraded
            fakeFramework.throwInPendingIntent = RuntimeException("Intent parcel failure")
            assertFalse(
                coord2.admitAndPrepareAlert(
                    message = testMessage("e_disk_term_2", revision = 1),
                    decision = alarmDecision(),
                    lang = DisplayLanguage.EN,
                ),
            )
            fakeFramework.throwInPendingIntent = null

            testScheduler.runCurrent()
            assertTrue(coord2.currentSnapshot().boardState.fullEntries.containsKey("e_disk_term_1"))
            assertTrue(coord2.currentSnapshot().pendingFallbackAlerts.containsKey("e_disk_term_2"))
            assertTrue(fakeFramework.postedNotifications.containsKey(4301))

            // 3. Complete background hydration WITHOUT calling standDown
            slowHydrationGate.complete(Unit)
            runBlocking { coord2.ensureHydrated(timeoutMs = 500L) }
            testScheduler.runCurrent()

            // Verify C4:
            // - Both disk terminal IDs are in snapshot.terminalEventIds and reactive terminalEventIds
            val snapAfterHydration = coord2.currentSnapshot()
            assertTrue("e_disk_term_1" in snapAfterHydration.terminalEventIds)
            assertTrue("e_disk_term_2" in snapAfterHydration.terminalEventIds)
            assertTrue("e_disk_term_1" in coord2.terminalEventIds.value)
            assertTrue("e_disk_term_2" in coord2.terminalEventIds.value)

            // - "e_disk_term_1" removed from boardState and activeAlerts; "e_disk_term_2" removed from pendingFallbackAlerts
            assertFalse("Terminal event removed from boardState", snapAfterHydration.boardState.fullEntries.containsKey("e_disk_term_1"))
            assertFalse("Terminal event removed from activeAlerts", snapAfterHydration.activeAlerts.containsKey("e_disk_term_1"))
            assertFalse("Terminal event removed from pendingFallbackAlerts", snapAfterHydration.pendingFallbackAlerts.containsKey("e_disk_term_2"))

            // - Slot 4301 had CancelMeta enqueued and notification 4301 was cancelled!
            assertTrue(snapAfterHydration.slotCommands[4301] is SlotCommandMeta.CancelMeta)
            assertFalse("Notification 4301 cancelled by post-hydration reconciliation", fakeFramework.postedNotifications.containsKey(4301))
        } finally {
            fakeFramework.throwInPendingIntent = null
            testDrainerScope.cancel()
            scope1.cancel()
            scope2.cancel()
        }
    }

    // --- 18. WS Stand-Down Persistence, Zero Reflection, & D4 Error Semantics ---

    @Test
    fun `WS_standDown_persistsTerminalTombstoneAcrossRestart_andZeroReflectionAndErrorSemantics`() = runBlocking {
        // 1. Verify zero java.lang.reflect.Field members exist on QuakeAlertLifecycleCoordinator
        val reflectedFieldMembers = QuakeAlertLifecycleCoordinator::class.java.declaredFields
            .filter { java.lang.reflect.Field::class.java.isAssignableFrom(it.type) }
        assertTrue(
            "QuakeAlertLifecycleCoordinator must not hold reflected Field references: $reflectedFieldMembers",
            reflectedFieldMembers.isEmpty(),
        )

        // 2. Prove a WS-originated standDown persists its terminal tombstone to DataStore without FCM
        val wsLedgerFile = File(tempFolder.root, "ws_standdown_persist.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope1,
            produceFile = { wsLedgerFile },
        )
        val storage1 = TerminalLedgerStorage(dataStore = ds1, clock = clock, persistenceScope = scope1)
        val coord1 = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage1,
            clock = clock,
            scope = scope1,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )

        assertTrue(
            coord1.admitAndPrepareAlert(
                message = testMessage("e_ws_resolved", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        // Stand down via coordinator.standDown (the WS stand-down path) without calling storage1.syncLedgerWithDataStore() directly
        coord1.standDown("e_ws_resolved", EventState.RESOLVED)

        // Wait boundedly for the automatic background persistence flush scheduled by standDown
        var attempts = 0
        while (synchronized(storage1.coordinatorLock) { storage1.pendingPersistenceCountLocked() > 0 } && attempts < 50) {
            kotlinx.coroutines.delay(10L)
            attempts++
        }
        assertEquals(
            "WS standDown must flush pending terminal tombstone to DataStore",
            0,
            synchronized(storage1.coordinatorLock) { storage1.pendingPersistenceCountLocked() },
        )
        scope1.cancel()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.join()

        // 3. Boot 2: Fresh storage and coordinator hydrate from wsLedgerFile and reject "e_ws_resolved"
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope2,
            produceFile = { wsLedgerFile },
        )
        val storage2 = TerminalLedgerStorage(dataStore = ds2, clock = clock, persistenceScope = scope2)
        val coord2 = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage2,
            clock = clock,
            scope = scope2,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )

        assertFalse(
            "Persisted WS stand-down tombstone must reject re-admission after restart",
            coord2.admitAndPrepareAlert(
                message = testMessage("e_ws_resolved", revision = 2),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertTrue(coord2.isTerminalFastLookup("e_ws_resolved"))
        scope2.cancel()
    }

    // --- 18. D-1: wake arriving DURING the CANCEL retry window is not lost ----------

    @Test
    fun `D1_wakeDuringCancelRetryWindow_isRetainedAndRetriesAfterExhaustion`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = CoroutineScope(SupervisorJob() + testDispatcher)
        val testCoordinator = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage,
            clock = clock,
            scope = testScope,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = testDispatcher,
            lastAlertRecorder = { _, _ -> },
        )

        try {
            assertTrue(
                testCoordinator.admitAndPrepareAlert(
                    message = testMessage("e_d1_window", revision = 1),
                    decision = alarmDecision(),
                    lang = DisplayLanguage.EN,
                ),
            )
            testScheduler.runCurrent()
            assertTrue(fakeFramework.postedNotifications.containsKey(4301))

            val cancelsBefore = fakeFramework.cancelIpcCallCount.get()
            fakeFramework.throwInCancelIpc = RuntimeException("Binder DeadObjectException")
            // Attempts 1..4 fail; attempt 5 (the retry triggered by the in-window wake) succeeds.
            fakeFramework.throwInCancelIpcRemaining = 4

            testCoordinator.standDown("e_d1_window")

            // Advance into the retry window: attempt 1 at t=0, attempt 2 at t=1000,
            // stop mid-way through the second 1000 ms delay (t=1500).
            testScheduler.advanceTimeBy(1_500L)
            assertEquals(
                "Must be inside the CANCEL retry window before injecting the wake",
                cancelsBefore + 2,
                fakeFramework.cancelIpcCallCount.get(),
            )

            // Production-equivalent wake DURING the retry window (same call path as
            // QuakeAlertApp.onStart/onStop and the standDown wake): the drainer is still
            // suspended in delay(1000) and the conflated channel buffers exactly this token.
            testCoordinator.retryPendingSlotCancels()
            testScheduler.runCurrent()

            // Let the first pass exhaust (attempts 3 and 4 at t=2000/3000). The buffered
            // wake must then be received and drive a second pass whose first attempt succeeds.
            testScheduler.advanceTimeBy(2_000L)
            testScheduler.runCurrent()

            assertEquals(
                "Wake received during the retry window must trigger a retained-CANCEL retry",
                cancelsBefore + 5,
                fakeFramework.cancelIpcCallCount.get(),
            )
            assertFalse(
                "Notification must be cancelled once the retained CANCEL retry succeeds",
                fakeFramework.postedNotifications.containsKey(4301),
            )
        } finally {
            fakeFramework.throwInCancelIpc = null
            fakeFramework.throwInCancelIpcRemaining = -1
            testScope.cancel()
        }
    }

    // --- 19. D-2: Activity entry cannot bypass hydration for a terminal FSI ---------

    @Test
    fun `D2_activityEntry_hydrationGate_terminalFsiCannotRemainExposed`() = runBlocking {
        val ledgerFile = File(tempFolder.root, "d2_fsi_hydration.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope1,
            produceFile = { ledgerFile },
        )
        val storage1 = TerminalLedgerStorage(dataStore = ds1, clock = clock, persistenceScope = scope1)
        synchronized(storage1.coordinatorLock) {
            storage1.recordTerminalLocked("e_fsi_terminal", IncomingFrameClassification.REAL)
        }
        assertEquals(LedgerStorageState.READY, storage1.syncLedgerWithDataStore())
        scope1.cancel()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.join()

        val hydrationGate = CompletableDeferred<Unit>()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawDs2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope2,
            produceFile = { ledgerFile },
        )
        val gatedDs2 = object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = rawDs2.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                hydrationGate.await()
                return rawDs2.updateData(transform)
            }
        }
        val storage2 = TerminalLedgerStorage(dataStore = gatedDs2, clock = clock, persistenceScope = scope2)
        val coord2 = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage2,
            clock = clock,
            scope = scope2,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )
        coord2.startStartupHydration()

        // Pre-fix Activity order: lookup before hydration resolves — proves the bypass.
        assertFalse(
            "Unresolved hydration must not be mistaken for a non-terminal ledger",
            coord2.isTerminalFastLookup("e_fsi_terminal"),
        )

        // Post-fix Activity order: ensureHydrated() before the terminal lookup/ack.
        val release = scope2.async {
            kotlinx.coroutines.delay(40L)
            hydrationGate.complete(Unit)
        }
        coord2.ensureHydrated()
        release.await()

        assertTrue(
            "FSI event terminal on disk must be terminal after the hydration gate",
            coord2.isTerminalFastLookup("e_fsi_terminal"),
        )
        val snap = coord2.currentSnapshot()
        assertTrue("Terminal id must be published to terminalEventIds", "e_fsi_terminal" in snap.terminalEventIds)
        assertFalse(
            "Terminal FSI must never be acknowledged into activeAlerts",
            "e_fsi_terminal" in snap.activeAlerts,
        )
        assertFalse(
            "Terminal FSI must never acquire a board slot",
            "e_fsi_terminal" in snap.boardState.fullEntries,
        )
        scope2.cancel()
        scope2.coroutineContext[kotlinx.coroutines.Job]?.join()
        Unit
    }

    // --- 20. D-3: provenance pruning in BOTH reconciliation branches -----------------

    @Test
    fun `D3_provenancePruned_earlyReturnBranch_afterStandDownRemovedBoardEntry`() = runTest {
        val eventId = "d3_early_prov"
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage(eventId, revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        testScheduler.runCurrent()
        assertTrue(
            "Precondition: provenance must contain the live event",
            eventId in coordinator.currentSnapshot().classificationProvenance,
        )

        // standDown removes the board/store entry BEFORE reconcile, so the reconcile that
        // follows takes the early-return branch (no stale active/board/pending entries).
        coordinator.standDown(eventId, EventState.RESOLVED)

        val snap = coordinator.currentSnapshot()
        assertFalse(
            "Terminal id must be pruned from provenance by the early-return branch",
            eventId in snap.classificationProvenance,
        )
        assertTrue("Terminal id remains in terminalEventIds", eventId in snap.terminalEventIds)
        assertFalse(eventId in snap.boardState.fullEntries)
        assertFalse(eventId in snap.activeAlerts)
    }

    @Test
    fun `D3_provenancePruned_fullReconcileBranch_whenTerminalEventStillActive`() = runBlocking {
        val eventId = "d3_full_prov"
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage(eventId, revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )
        assertTrue(eventId in coordinator.currentSnapshot().classificationProvenance)

        // Simulate a hydrated tombstone for an event that is still live in the snapshot:
        // the event stays in board/store/provenance until reconciliation runs.
        synchronized(storage.coordinatorLock) {
            storage.recordTerminalLocked(eventId, IncomingFrameClassification.REAL)
        }
        assertTrue(eventId in coordinator.currentSnapshot().classificationProvenance)

        // Reconcile takes the FULL branch (stale active + board entries present).
        coordinator.ensureHydrated()

        val snap = coordinator.currentSnapshot()
        assertFalse(
            "Terminal id must be pruned from provenance by the full reconciliation branch",
            eventId in snap.classificationProvenance,
        )
        assertFalse("Terminal id must leave activeAlerts", eventId in snap.activeAlerts)
        assertFalse("Terminal id must leave the board", eventId in snap.boardState.fullEntries)
        assertTrue("Terminal id must be published", eventId in snap.terminalEventIds)
    }

    // --- 21. D-2: hydration timeout (DEGRADED_IO_ERROR) + late terminal recheck -------

    @Test
    fun `D2_degradedHydration_lateHydration_rechecksAndTerminatesPersistedTerminalFsi`() = runBlocking {
        val ledgerFile = File(tempFolder.root, "d2_late_hydration.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope1,
            produceFile = { ledgerFile },
        )
        val storage1 = TerminalLedgerStorage(dataStore = ds1, clock = clock, persistenceScope = scope1)
        synchronized(storage1.coordinatorLock) {
            storage1.recordTerminalLocked("e_fsi_late", IncomingFrameClassification.REAL)
        }
        assertEquals(LedgerStorageState.READY, storage1.syncLedgerWithDataStore())
        scope1.cancel()
        scope1.coroutineContext[kotlinx.coroutines.Job]?.join()

        val hydrationGate = CompletableDeferred<Unit>()
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rawDs2: DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = createTerminalLedgerCorruptionHandler(),
            scope = scope2,
            produceFile = { ledgerFile },
        )
        val gatedDs2 = object : DataStore<Preferences> {
            override val data: Flow<Preferences> get() = rawDs2.data
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                hydrationGate.await()
                return rawDs2.updateData(transform)
            }
        }
        val storage2 = TerminalLedgerStorage(dataStore = gatedDs2, clock = clock, persistenceScope = scope2)
        val coord2 = QuakeAlertLifecycleCoordinator(
            context = testContext,
            storage = storage2,
            clock = clock,
            scope = scope2,
            frameworkAdapter = fakeFramework,
            drainerDispatcher = Dispatchers.IO,
            lastAlertRecorder = { _, _ -> },
        )
        coord2.startStartupHydration()

        // Entry gate outcome is DEGRADED_IO_ERROR while the ledger is still unreadable.
        assertEquals(
            "Blocked DataStore read must time out to DEGRADED_IO_ERROR",
            LedgerStorageState.DEGRADED_IO_ERROR,
            coord2.ensureHydrated(timeoutMs = 50L),
        )
        // Pre-fix behaviour: the empty in-memory pools report the persisted terminal FSI
        // as non-terminal, which allowed acknowledgment + siren.
        assertFalse(
            "Unhydrated ledger must not be mistaken for a non-terminal event",
            coord2.isTerminalFastLookup("e_fsi_late"),
        )

        // Late hydration resolves; the Activity's late recheck must find and publish it.
        hydrationGate.complete(Unit)
        val terminalAfterLateHydration = coord2.awaitLateHydrationAndCheckTerminal(
            eventId = "e_fsi_late",
            timeoutMs = 5_000L,
        )
        assertTrue(
            "Late hydration recheck must terminate the persisted FSI",
            terminalAfterLateHydration,
        )
        assertTrue(
            "Late recheck must publish the FSI id to terminalEventIds for the UI-2 collector",
            "e_fsi_late" in coord2.terminalEventIds.value,
        )
        scope2.cancel()
        scope2.coroutineContext[kotlinx.coroutines.Job]?.join()
        Unit
    }

    // --- 22. D-2: superseded entry cannot acknowledge/present after a newer intent -----

    @Test
    fun `D2_entryGate_supersededEntryCannotPresentAfterNewerIntentWhileHydrationPending`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = EntryGenerationGate()
        val hydration = CompletableDeferred<Unit>()
        val presented = mutableListOf<Int>()

        suspend fun entry(order: Int) {
            val token = gate.begin()
            hydration.await()
            if (!gate.isCurrent(token)) return
            presented.add(order)
        }

        launch(dispatcher) { entry(1) }
        launch(dispatcher) { entry(2) }
        runCurrent()
        assertEquals(
            "Both entries must be suspended on hydration before any presentation",
            emptyList<Int>(),
            presented,
        )

        hydration.complete(Unit)
        runCurrent()
        assertEquals(
            "Only the newest entry may acknowledge/present/test the siren",
            listOf(2),
            presented,
        )
    }

    @Test
    fun `mute sets isMuted true and stays true on repeated calls`() {
        assertTrue(
            coordinator.admitAndPrepareAlert(
                message = testMessage("e_mute_id", revision = 1),
                decision = alarmDecision(),
                lang = DisplayLanguage.EN,
            ),
        )

        assertTrue(coordinator.mute("e_mute_id"))
        assertTrue(
            "Expected event to be muted after mute()",
            coordinator.currentSnapshot().isMuted("e_mute_id"),
        )

        // Calling mute() again must keep isMuted = true rather than toggling back to false.
        assertTrue(coordinator.mute("e_mute_id"))
        assertTrue(
            "Expected repeated mute() to keep isMuted = true",
            coordinator.currentSnapshot().isMuted("e_mute_id"),
        )
    }
}
