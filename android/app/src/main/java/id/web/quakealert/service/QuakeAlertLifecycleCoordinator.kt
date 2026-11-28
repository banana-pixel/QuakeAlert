// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import id.web.quakealert.R
import id.web.quakealert.data.AppSettingsRepository
import id.web.quakealert.data.local.TerminalLedgerStorage
import id.web.quakealert.data.network.mapper.intensityValueLabel
import id.web.quakealert.device.canPostNotifications
import id.web.quakealert.domain.AcceptedAlert
import id.web.quakealert.domain.ActiveAlertBoard
import id.web.quakealert.domain.ActiveAlertStore
import id.web.quakealert.domain.AlertDecision
import id.web.quakealert.domain.AlertDedup
import id.web.quakealert.domain.AlertType
import id.web.quakealert.domain.ClockSnapshot
import id.web.quakealert.domain.ClockSource
import id.web.quakealert.domain.DeadlineRecord
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.EventState
import id.web.quakealert.domain.IncomingFrameClassification
import id.web.quakealert.domain.LedgerStorageState
import id.web.quakealert.domain.PutResult
import id.web.quakealert.domain.RaiseOutcomeLog
import id.web.quakealert.domain.TerminalDecision
import id.web.quakealert.domain.WsAlertMessage
import id.web.quakealert.domain.normalizeRecord
import id.web.quakealert.domain.saturatingAdd
import id.web.quakealert.ui.warning.WarningActivity
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class BuildQuality { FULL, MINIMAL }

data class PrebuiltKey(
    val eventId: String,
    val notificationId: Int,
    val isUpdate: Boolean,
    val isTest: Boolean,
    val isLocalWarning: Boolean,
)

data class VerifiedIntentD7Metadata(
    val eventId: String,
    val isTest: Boolean,
    val isLocalWarning: Boolean,
)

data class CachedBuild(
    val key: PrebuiltKey,
    val notification: Notification,
    val quality: BuildQuality,
    val extraActiveCount: Int,
    val intentMetadata: VerifiedIntentD7Metadata,
)

data class BoardSlotSnapshot(
    val eventId: String,
    val notificationId: Int,
    val sounded: Boolean,
    val muted: Boolean,
)

data class ImmutableBoardState(
    val fullEntries: Map<String, BoardSlotSnapshot> = emptyMap(),
    val collapsedIds: Set<String> = emptySet(),
    val freeIds: List<Int> = listOf(4301, 4302, 4303),
) {
    fun extraActiveCount(): Int {
        val total = fullEntries.size + collapsedIds.size
        return (total - if (selectedId() == null) 0 else 1).coerceAtLeast(0)
    }

    fun selectedId(): String? =
        fullEntries.values.lastOrNull { it.sounded }?.eventId ?: fullEntries.keys.lastOrNull()

    fun isMuted(eventId: String): Boolean = fullEntries[eventId]?.muted ?: false

    companion object {
        val EMPTY = ImmutableBoardState()
    }
}

data class DedupEntry(
    val timestampMs: Long,
    val revision: Int,
    val rank: Int,
)

data class PendingFallbackEntry(
    val acceptedAlert: AcceptedAlert,
    val classification: IncomingFrameClassification,
    val deadline: DeadlineRecord,
)

sealed interface SlotCommandMeta {
    val notificationId: Int
    val generation: Long

    data class PostMeta(
        override val notificationId: Int,
        override val generation: Long,
        val eventId: String,
    ) : SlotCommandMeta

    data class CancelMeta(
        override val notificationId: Int,
        override val generation: Long,
    ) : SlotCommandMeta
}

/**
 * Immutable aggregate snapshot of all live alert coordination state (CKPT-T04-058 D6).
 * Every collection is unmodifiable and pre-allocated with zero retained mutable references.
 */
data class CoordinatorSnapshot(
    val boardState: ImmutableBoardState = ImmutableBoardState.EMPTY,
    val dedupEntries: Map<String, DedupEntry> = emptyMap(),
    val activeAlerts: Map<String, AcceptedAlert> = emptyMap(),
    val classificationProvenance: Map<String, IncomingFrameClassification> = emptyMap(),
    val pendingFallbackAlerts: Map<String, PendingFallbackEntry> = emptyMap(),
    val slotCommands: Map<Int, SlotCommandMeta> = emptyMap(),
    val terminalEventIds: Set<String> = emptySet(),
    val mutedEventIds: Set<String> = emptySet(),
) {
    /**
     * Authoritative check whether [eventId] is currently active in either the in-app presentation
     * store ([activeAlerts], including slotless B2-A alerts) or [boardState].
     */
    fun isEventActive(eventId: String): Boolean =
        eventId.isNotBlank() && (
            activeAlerts.containsKey(eventId) ||
                boardState.fullEntries.containsKey(eventId) ||
                boardState.collapsedIds.contains(eventId)
            )

    /**
     * Total number of coexisting active events beyond the primary displayed one,
     * counting both board-allocated events and slotless B2-A active alerts.
     */
    fun extraActiveCount(): Int {
        val total = (boardState.fullEntries.keys + boardState.collapsedIds + activeAlerts.keys).size
        return (total - 1).coerceAtLeast(0)
    }

    /**
     * Whether [eventId] is muted in either [boardState] or [mutedEventIds] (for slotless B2-A alerts).
     */
    fun isMuted(eventId: String): Boolean =
        boardState.isMuted(eventId) || mutedEventIds.contains(eventId)

    companion object {
        val EMPTY = CoordinatorSnapshot()
    }
}

sealed interface FallbackAckResult {
    data class CommittedPending(val alert: AcceptedAlert) : FallbackAckResult
    data class AlreadyCommittedExact(val alert: AcceptedAlert) : FallbackAckResult
    data class RejectedStaleOrMismatched(val currentActiveAlert: AcceptedAlert?) : FallbackAckResult
    data object RejectedExpiredEvictedOrTerminal : FallbackAckResult
}

private sealed interface DrainerWork {
    data class Post(
        val notificationId: Int,
        val generation: Long,
        val eventId: String,
        val notification: Notification,
        val message: WsAlertMessage,
        val decision: AlertDecision,
        val lang: DisplayLanguage,
    ) : DrainerWork

    data class Cancel(
        val notificationId: Int,
        val generation: Long,
    ) : DrainerWork
}

private class SlotDrainerHandle(
    val slotId: Int,
    var channel: Channel<Unit>,
    var job: Job,
)

private data class PreparedSlotNotification(
    val generation: Long,
    val eventId: String,
    val notification: Notification,
    val message: WsAlertMessage,
    val decision: AlertDecision,
    val lang: DisplayLanguage,
)

/**
 * Pure raw-bundle type validator enforcing D7 requirements:
 * - EXTRA_EVENT_ID: present, runtime type is kotlin.String, non-blank, exact match to expectedEventId.
 * - EXTRA_IS_TEST: present, runtime type is java.lang.Boolean / kotlin.Boolean, exact match to expectedIsTest.
 * - EXTRA_IS_LOCAL_WARNING: present, runtime type is java.lang.Boolean / kotlin.Boolean, exact match to expectedIsLocalWarning.
 */
fun validateRawExtrasD7Strict(
    containsKey: (String) -> Boolean,
    getExtra: (String) -> Any?,
    expectedEventId: String,
    expectedIsTest: Boolean,
    expectedIsLocalWarning: Boolean,
): VerifiedIntentD7Metadata {
    require(expectedEventId.isNotBlank()) { "expectedEventId must be non-blank" }
    if (!containsKey(WarningActivity.EXTRA_EVENT_ID)) {
        throw IllegalArgumentException("D7 violation: missing ${WarningActivity.EXTRA_EVENT_ID}")
    }
    if (!containsKey(WarningActivity.EXTRA_IS_TEST)) {
        throw IllegalArgumentException("D7 violation: missing ${WarningActivity.EXTRA_IS_TEST}")
    }
    if (!containsKey(WarningActivity.EXTRA_IS_LOCAL_WARNING)) {
        throw IllegalArgumentException("D7 violation: missing ${WarningActivity.EXTRA_IS_LOCAL_WARNING}")
    }

    val rawEventId: Any? = getExtra(WarningActivity.EXTRA_EVENT_ID)
    val rawIsTest: Any? = getExtra(WarningActivity.EXTRA_IS_TEST)
    val rawIsLocalWarning: Any? = getExtra(WarningActivity.EXTRA_IS_LOCAL_WARNING)

    if (rawEventId !is String || rawEventId.isBlank() || rawEventId != expectedEventId) {
        throw IllegalArgumentException(
            "D7 violation: ${WarningActivity.EXTRA_EVENT_ID} must be non-blank String == '$expectedEventId', got ${rawEventId?.javaClass?.name}($rawEventId)"
        )
    }
    if (rawIsTest !is Boolean || rawIsTest != expectedIsTest) {
        throw IllegalArgumentException(
            "D7 violation: ${WarningActivity.EXTRA_IS_TEST} must be Boolean == $expectedIsTest, got ${rawIsTest?.javaClass?.name}($rawIsTest)"
        )
    }
    if (rawIsLocalWarning !is Boolean || rawIsLocalWarning != expectedIsLocalWarning) {
        throw IllegalArgumentException(
            "D7 violation: ${WarningActivity.EXTRA_IS_LOCAL_WARNING} must be Boolean == $expectedIsLocalWarning, got ${rawIsLocalWarning?.javaClass?.name}($rawIsLocalWarning)"
        )
    }

    return VerifiedIntentD7Metadata(
        eventId = rawEventId,
        isTest = rawIsTest,
        isLocalWarning = rawIsLocalWarning,
    )
}

/**
 * Validates raw [Intent.extras] types and values against D7 requirements.
 */
fun validateIntentD7ExtrasStrict(
    intent: Intent,
    expectedEventId: String,
    expectedIsTest: Boolean,
    expectedIsLocalWarning: Boolean,
): VerifiedIntentD7Metadata {
    val bundle: Bundle = intent.extras
        ?: throw IllegalArgumentException("D7 violation: Intent.extras is null")

    return validateRawExtrasD7Strict(
        containsKey = { bundle.containsKey(it) },
        getExtra = { @Suppress("DEPRECATION") bundle.get(it) },
        expectedEventId = expectedEventId,
        expectedIsTest = expectedIsTest,
        expectedIsLocalWarning = expectedIsLocalWarning,
    )
}

/**
 * Injection adapter for testing framework calls without invoking real OS methods.
 */
interface NotificationFrameworkAdapter {
    fun createActivityPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        flags: Int,
    ): PendingIntent

    fun buildNotification(builder: NotificationCompat.Builder): Notification

    fun notify(context: Context, notificationId: Int, notification: Notification)

    fun cancel(context: Context, notificationId: Int)

    fun canUseFullScreenIntent(context: Context): Boolean

    fun canPost(context: Context): Boolean

    fun launchActivityDirect(context: Context, intent: Intent)

    fun createWarningIntent(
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
    ): Intent

    fun createMinimalFallbackIntent(
        context: Context,
        eventId: String,
        isTest: Boolean,
        isLocalWarning: Boolean,
        eventRevision: Int,
        semanticRank: Int,
    ): Intent

    fun validateIntentD7Extras(
        intent: Intent,
        expectedEventId: String,
        expectedIsTest: Boolean,
        expectedIsLocalWarning: Boolean,
    ): VerifiedIntentD7Metadata
}

open class DefaultNotificationFrameworkAdapter : NotificationFrameworkAdapter {
    override fun createActivityPendingIntent(
        context: Context,
        requestCode: Int,
        intent: Intent,
        flags: Int,
    ): PendingIntent = PendingIntent.getActivity(context, requestCode, intent, flags)

    override fun buildNotification(builder: NotificationCompat.Builder): Notification = builder.build()

    // Upstream admission checks canPost(context) and executeDrainerWorkItem catches SecurityException (RuntimeException).
    @SuppressLint("MissingPermission")
    override fun notify(context: Context, notificationId: Int, notification: Notification) {
        NotificationManagerCompat.from(context).notify(notificationId, notification)
    }

    override fun cancel(context: Context, notificationId: Int) {
        NotificationManagerCompat.from(context).cancel(notificationId)
    }

    override fun canUseFullScreenIntent(context: Context): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val manager = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
        return try {
            manager.canUseFullScreenIntent()
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun canPost(context: Context): Boolean = context.canPostNotifications()

    override fun launchActivityDirect(context: Context, intent: Intent) {
        context.startActivity(intent)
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
    ): Intent = WarningActivity.intent(
        context = context,
        eventId = eventId,
        intensityValue = intensityValue,
        locationName = locationName,
        distanceKm = distanceKm,
        isTest = isTest,
        isLocalWarning = isLocalWarning,
        activeCount = activeCount,
        langTag = langTag,
        eventRevision = eventRevision,
        semanticRank = semanticRank,
    )

    override fun createMinimalFallbackIntent(
        context: Context,
        eventId: String,
        isTest: Boolean,
        isLocalWarning: Boolean,
        eventRevision: Int,
        semanticRank: Int,
    ): Intent = WarningActivity.minimalFallbackIntent(
        context = context,
        eventId = eventId,
        isTest = isTest,
        isLocalWarning = isLocalWarning,
        eventRevision = eventRevision,
        semanticRank = semanticRank,
    )

    override fun validateIntentD7Extras(
        intent: Intent,
        expectedEventId: String,
        expectedIsTest: Boolean,
        expectedIsLocalWarning: Boolean,
    ): VerifiedIntentD7Metadata = validateIntentD7ExtrasStrict(
        intent = intent,
        expectedEventId = expectedEventId,
        expectedIsTest = expectedIsTest,
        expectedIsLocalWarning = expectedIsLocalWarning,
    )
}

/**
 * Single authoritative lifecycle coordination authority for earthquake alert mutations
 * (CKPT-T04-058 Slice 3).
 *
 * Encapsulates [TerminalLedgerStorage], [AlertDedup], [ActiveAlertBoard], and [ActiveAlertStore]
 * under [coordinatorLock]. All lifecycle state mutations route through this class.
 */
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QuakeAlertLifecycleCoordinator(
    private val context: Context,
    val storage: TerminalLedgerStorage,
    val clock: ClockSource,
    private val scope: CoroutineScope,
    private val frameworkAdapter: NotificationFrameworkAdapter = DefaultNotificationFrameworkAdapter(),
    private val drainerDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val lastAlertRecorder: ((summary: String, epochMs: Long) -> Unit)? = null,
    private val onNonFatalError: ((String, Throwable) -> Unit)? = null,
) {
    val coordinatorLock: Any get() = storage.coordinatorLock

    internal val board: ActiveAlertBoard = ActiveAlertBoard(
        maxFull = ActiveAlertBoard.MAX_FULL,
        coordinatorLock = coordinatorLock,
    )

    internal val dedup: AlertDedup = AlertDedup(coordinatorLock = coordinatorLock)

    internal val store: ActiveAlertStore = ActiveAlertStore(coordinatorLock = coordinatorLock)

    private val _snapshot = MutableStateFlow(CoordinatorSnapshot.EMPTY)
    val snapshot: StateFlow<CoordinatorSnapshot> = _snapshot.asStateFlow()

    private val _terminalEventIds = MutableStateFlow<Set<String>>(emptySet())
    val terminalEventIds: StateFlow<Set<String>> = _terminalEventIds.asStateFlow()

    // Drainer state guarded by coordinatorLock
    private val drainerHandles = HashMap<Int, SlotDrainerHandle>()
    private val lastDispatchedGeneration = HashMap<Int, Long>()
    private val slotPreparedNotifications = HashMap<Int, PreparedSlotNotification>()
    private var nextSlotGeneration: Long = 0L

    init {
        // Initialize drainer handles for 4301..4303
        synchronized(coordinatorLock) {
            for (nid in ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL) {
                spawnSlotDrainerLocked(nid)
            }
        }
    }

    fun currentSnapshot(): CoordinatorSnapshot = _snapshot.value

    fun activeNotificationEventId(): String = synchronized(coordinatorLock) {
        board.selectedId() ?: ""
    }

    fun isSlotLive(eventId: String): Boolean = synchronized(coordinatorLock) {
        eventId.isNotBlank() && board.notificationIdFor(eventId) != null
    }

    private val trackedTerminalIds = LinkedHashSet<String>()

    @Volatile
    private var hydrationOutcomeReached: Boolean = false
    private var lateHydrationReconcileJob: Job? = null
    private var persistenceFlushJob: Job? = null

    private fun pruneAndSnapshotTerminalIdsLocked(snap: ClockSnapshot = clock.snapshot()): Set<String> {
        check(Thread.holdsLock(coordinatorLock))
        val maxBounded = storage.realCapacity + storage.testCapacity
        val iterator = trackedTerminalIds.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (!storage.isTerminalLocked(id, snap)) {
                iterator.remove()
            }
        }
        while (trackedTerminalIds.size > maxBounded) {
            val oldest = trackedTerminalIds.firstOrNull() ?: break
            trackedTerminalIds.remove(oldest)
        }
        val immutableIds = Collections.unmodifiableSet(LinkedHashSet(trackedTerminalIds))
        _terminalEventIds.value = immutableIds
        return immutableIds
    }

    private fun snapshotDedupEntriesLocked(): Map<String, DedupEntry> {
        check(Thread.holdsLock(coordinatorLock))
        val raw = dedup.snapshotEntriesLocked()
        if (raw.isEmpty()) return emptyMap()
        val copy = LinkedHashMap<String, DedupEntry>(raw.size)
        for ((k, v) in raw) {
            copy[k] = DedupEntry(
                timestampMs = v.timestampMs,
                revision = v.revision,
                rank = v.rank,
            )
        }
        return Collections.unmodifiableMap(copy)
    }

    /**
     * Launches non-blocking startup hydration and post-hydration reconciliation on [scope] (CKPT-T04-058 C1/C4).
     * Safe to invoke from `Application.onCreate()` on Android's main thread.
     */
    fun startStartupHydration(timeoutMs: Long = L5_HYDRATION_BUDGET_MS): Job {
        return scope.launch(drainerDispatcher) {
            ensureHydrated(timeoutMs)
        }
    }

    /**
     * Suspends until terminal ledger hydration completes or reaches [timeoutMs] (default `500 ms`),
     * then immediately reconciles hydrated terminal IDs into [snapshot], [terminalEventIds],
     * [board], [store], and per-slot `CANCEL` commands (CKPT-T04-058 C1/C4).
     */
    suspend fun ensureHydrated(timeoutMs: Long = L5_HYDRATION_BUDGET_MS): LedgerStorageState {
        check(!Thread.holdsLock(coordinatorLock)) {
            "ensureHydrated must not be called while holding coordinatorLock"
        }
        val state = storage.ensureHydrated(timeoutMs)
        val slotsToWake = synchronized(coordinatorLock) {
            hydrationOutcomeReached = true
            reconcileWithStorageIfNeededLocked(clock.snapshot())
            if (state == LedgerStorageState.DEGRADED_IO_ERROR && lateHydrationReconcileJob?.isActive != true) {
                lateHydrationReconcileJob = scope.launch(drainerDispatcher) {
                    storage.ensureHydrated(LATE_HYDRATION_OBSERVE_TIMEOUT_MS)
                    val lateWakeSlots = synchronized(coordinatorLock) {
                        reconcileWithStorageIfNeededLocked(clock.snapshot())
                        collectUnsatisfiedCancelSlotIdsLocked()
                    }
                    for (slotId in lateWakeSlots) {
                        wakeSlotDrainerSafe(slotId)
                    }
                }
            }
            collectUnsatisfiedCancelSlotIdsLocked()
        }
        for (slotId in slotsToWake) {
            wakeSlotDrainerSafe(slotId)
        }
        return state
    }

    /**
     * Bounded late-hydration recheck for an already-presented FSI event (D-2).
     *
     * The Activity's entry gate uses the 500 ms hydration outcome; when that outcome is
     * [LedgerStorageState.DEGRADED_IO_ERROR] the ledger may still become readable later.
     * This awaits that late outcome for at most [timeoutMs], reconciles, and reports
     * whether [eventId] is terminal — publishing it to [terminalEventIds] so the UI-2
     * collector and the caller can stand the presentation down.
     *
     * Suspends only on the storage hydration bounded wait; never on IPC, and never
     * unbounded when the late outcome does not arrive.
     */
    suspend fun awaitLateHydrationAndCheckTerminal(
        eventId: String,
        timeoutMs: Long = LATE_HYDRATION_OBSERVE_TIMEOUT_MS,
    ): Boolean {
        check(!Thread.holdsLock(coordinatorLock)) {
            "awaitLateHydrationAndCheckTerminal must not be called while holding coordinatorLock"
        }
        if (eventId.isBlank()) return false
        storage.ensureHydrated(timeoutMs)
        return synchronized(coordinatorLock) {
            hydrationOutcomeReached = true
            // reconcile prunes this id again if the hydrated ledger says it is not terminal,
            // and publishes it to terminalEventIds when it is.
            trackedTerminalIds.add(eventId)
            reconcileWithStorageIfNeededLocked(clock.snapshot())
            storage.isTerminalLocked(eventId)
        }
    }

    private fun ensureHydratedBeforeAdmission(timeoutMs: Long = L5_HYDRATION_BUDGET_MS) {
        check(!Thread.holdsLock(coordinatorLock)) {
            "ensureHydratedBeforeAdmission must not be called while holding coordinatorLock"
        }
        val alreadyReachedOutcome = synchronized(coordinatorLock) {
            if (hydrationOutcomeReached) {
                reconcileWithStorageIfNeededLocked(clock.snapshot())
                true
            } else {
                false
            }
        }
        if (alreadyReachedOutcome) return

        kotlinx.coroutines.runBlocking {
            ensureHydrated(timeoutMs)
        }
    }

    private fun scheduleBoundedPersistenceLocked(snap: ClockSnapshot) {
        check(Thread.holdsLock(coordinatorLock))
        if (storage.pendingPersistenceCountLocked(snap) <= 0) return
        if (persistenceFlushJob?.isActive == true) return
        persistenceFlushJob = scope.launch(drainerDispatcher) {
            persistTerminalLedgerBounded(0L)
        }
    }

    fun isTerminalFastLookup(eventId: String): Boolean = synchronized(coordinatorLock) {
        if (eventId.isBlank()) return@synchronized false
        val snap = clock.snapshot()
        val isTerm = storage.isTerminalLocked(eventId, snap)
        if (isTerm) {
            trackedTerminalIds.add(eventId)
        }
        val nextTerminalIds = pruneAndSnapshotTerminalIdsLocked(snap)
        val current = _snapshot.value
        if (nextTerminalIds != current.terminalEventIds) {
            _snapshot.value = current.copy(terminalEventIds = nextTerminalIds)
        }
        isTerm
    }

    /**
     * Bounded persistence wait for terminal stand-down paths (CKPT-T04-058 L5).
     * Persistence wait capped at frozen maximum of 200 ms with zero-floor math.
     */
    suspend fun persistTerminalLedgerBounded(elapsedSinceStartMs: Long = 0L): LedgerStorageState {
        check(!Thread.holdsLock(coordinatorLock)) {
            "persistTerminalLedgerBounded must not be called while holding coordinatorLock"
        }
        val remainingPersistBudgetMs = minOf(
            L5_PERSISTENCE_BUDGET_MS,
            (L5_HYDRATION_BUDGET_MS - elapsedSinceStartMs).coerceAtLeast(0L),
        )
        if (remainingPersistBudgetMs <= 0L) {
            return synchronized(coordinatorLock) {
                reconcileWithStorageIfNeededLocked(clock.snapshot())
                storage.currentStorageStateLocked()
            }
        }
        val shouldSync = synchronized(coordinatorLock) {
            !hydrationOutcomeReached || storage.pendingPersistenceCountLocked() > 0
        }
        if (!shouldSync) {
            return synchronized(coordinatorLock) {
                reconcileWithStorageIfNeededLocked(clock.snapshot())
                storage.currentStorageStateLocked()
            }
        }
        val outcome = withTimeoutOrNull(remainingPersistBudgetMs) {
            storage.syncLedgerWithDataStore()
        }
        return synchronized(coordinatorLock) {
            if (outcome != null) {
                hydrationOutcomeReached = true
            }
            reconcileWithStorageIfNeededLocked(clock.snapshot())
            outcome ?: storage.currentStorageStateLocked()
        }
    }

    fun toggleMute(eventId: String): Boolean = synchronized(coordinatorLock) {
        if (eventId.isBlank()) return@synchronized false
        val currentSnap = _snapshot.value
        val currentMuted = currentSnap.isMuted(eventId) || board.isMuted(eventId)
        val nextMuted = !currentMuted
        board.setMuted(eventId, nextMuted)

        val updatedSlots = currentSnap.boardState.fullEntries.toMutableMap()
        val slot = updatedSlots[eventId]
        val nextBoardState = if (slot != null) {
            updatedSlots[eventId] = slot.copy(muted = nextMuted)
            currentSnap.boardState.copy(fullEntries = Collections.unmodifiableMap(updatedSlots))
        } else {
            currentSnap.boardState
        }
        val nextMutedSet = if (nextMuted) {
            Collections.unmodifiableSet(LinkedHashSet(currentSnap.mutedEventIds + eventId))
        } else {
            Collections.unmodifiableSet(LinkedHashSet(currentSnap.mutedEventIds - eventId))
        }
        _snapshot.value = currentSnap.copy(
            boardState = nextBoardState,
            mutedEventIds = nextMutedSet,
        )
        nextMuted
    }

    /**
     * Authoritative cold-start REST load path registration under [coordinatorLock] (CKPT-T04-058 D6 / C2).
     *
     * Requires real `eventRevision > 0` and `semanticRank > 0` from the REST source; if either is
     * missing or `<= 0`, routes to [raiseNonAuthoritativeColdStartAlert] without fabricating values
     * or weakening monotonic ordering.
     */
    fun raiseColdStartAlert(
        alert: AcceptedAlert,
        sounded: Boolean,
    ): Boolean {
        if (alert.eventId.isBlank()) return false
        if (alert.eventRevision <= 0 || alert.semanticRank <= 0) {
            return raiseNonAuthoritativeColdStartAlert(
                eventId = alert.eventId,
                isTest = alert.isTest,
                sounded = sounded,
            )
        }
        ensureHydratedBeforeAdmission()
        val (shouldSound, slotsToWake) = synchronized(coordinatorLock) {
            val snap = clock.snapshot()
            reconcileWithStorageIfNeededLocked(snap)
            val frameClassification = if (alert.isTest) {
                IncomingFrameClassification.TEST
            } else {
                IncomingFrameClassification.REAL
            }
            val ownsLiveSlot = board.notificationIdFor(alert.eventId) != null
            val terminalDecision = storage.evaluateAdmissionLocked(
                eventId = alert.eventId,
                frameClassification = frameClassification,
                ownsLiveSlot = ownsLiveSlot,
            )
            if (terminalDecision == TerminalDecision.REJECTED_TERMINAL) {
                trackedTerminalIds.add(alert.eventId)
                val nextTermIds = pruneAndSnapshotTerminalIdsLocked(snap)
                if (nextTermIds != _snapshot.value.terminalEventIds) {
                    _snapshot.value = _snapshot.value.copy(terminalEventIds = nextTermIds)
                }
            }
            if (
                terminalDecision != TerminalDecision.PROCEED_NOT_TERMINAL &&
                terminalDecision != TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION
            ) {
                return@synchronized Pair(false, collectUnsatisfiedCancelSlotIdsLocked())
            }

            val currentSnap = _snapshot.value
            val dedupKey = "${AlertType.EARTHQUAKE_ALERT.name}:${alert.eventId}"
            val recordedInDedup = dedup.recordEntryLocked(
                key = dedupKey,
                timestampMs = snap.elapsedRealtimeMs,
                revision = alert.eventRevision,
                rank = alert.semanticRank,
            )
            if (!recordedInDedup) {
                // A newer or equal (revision, rank) was already recorded by a realtime frame.
                // Never downgrade dedup or ActiveAlertStore; ensure board slot exists without re-sounding.
                val upsertResult = board.upsert(alert.eventId, sounded = false)
                if (upsertResult.collapsedId != null) {
                    store.remove(upsertResult.collapsedId)
                }
                val nextBoardSnapshot = ImmutableBoardState(
                    fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
                    collapsedIds = board.collapsedIds(),
                    freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                        .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
                )
                _snapshot.value = currentSnap.copy(
                    boardState = nextBoardSnapshot,
                    dedupEntries = snapshotDedupEntriesLocked(),
                    activeAlerts = store.alerts.value,
                )
                return@synchronized Pair(false, collectUnsatisfiedCancelSlotIdsLocked())
            }

            val upsertResult = board.upsert(alert.eventId, sounded = sounded)
            store.record(alert)
            if (upsertResult.collapsedId != null) {
                store.remove(upsertResult.collapsedId)
            }

            val nextBoardSnapshot = ImmutableBoardState(
                fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
                collapsedIds = board.collapsedIds(),
                freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                    .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
            )

            val nextClass = currentSnap.classificationProvenance + (alert.eventId to frameClassification)

            _snapshot.value = currentSnap.copy(
                boardState = nextBoardSnapshot,
                dedupEntries = snapshotDedupEntriesLocked(),
                activeAlerts = store.alerts.value,
                classificationProvenance = Collections.unmodifiableMap(nextClass),
            )

            val muted = _snapshot.value.isMuted(alert.eventId)
            Pair(sounded && !muted, collectUnsatisfiedCancelSlotIdsLocked())
        }
        for (slotId in slotsToWake) {
            wakeSlotDrainerSafe(slotId)
        }
        return shouldSound
    }

    /**
     * Explicit non-authoritative cold-start registration for REST responses that do not carry
     * `eventRevision` or `eventState` (CKPT-T04-058 C2).
     *
     * Registers the event on [ActiveAlertBoard] for coexistence and mute tracking without
     * inventing revision/rank values or polluting [AlertDedup] / [ActiveAlertStore].
     */
    fun raiseNonAuthoritativeColdStartAlert(
        eventId: String,
        isTest: Boolean = false,
        sounded: Boolean = true,
    ): Boolean {
        if (eventId.isBlank()) return false
        ensureHydratedBeforeAdmission()
        val (shouldSound, slotsToWake) = synchronized(coordinatorLock) {
            val snap = clock.snapshot()
            reconcileWithStorageIfNeededLocked(snap)
            val frameClassification = if (isTest) {
                IncomingFrameClassification.TEST
            } else {
                IncomingFrameClassification.REAL
            }
            val ownsLiveSlot = board.notificationIdFor(eventId) != null
            val terminalDecision = storage.evaluateAdmissionLocked(
                eventId = eventId,
                frameClassification = frameClassification,
                ownsLiveSlot = ownsLiveSlot,
            )
            if (terminalDecision == TerminalDecision.REJECTED_TERMINAL) {
                trackedTerminalIds.add(eventId)
                val nextTermIds = pruneAndSnapshotTerminalIdsLocked(snap)
                if (nextTermIds != _snapshot.value.terminalEventIds) {
                    _snapshot.value = _snapshot.value.copy(terminalEventIds = nextTermIds)
                }
            }
            if (
                terminalDecision != TerminalDecision.PROCEED_NOT_TERMINAL &&
                terminalDecision != TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION
            ) {
                return@synchronized Pair(false, collectUnsatisfiedCancelSlotIdsLocked())
            }

            val currentSnap = _snapshot.value
            val dedupKey = "${AlertType.EARTHQUAKE_ALERT.name}:$eventId"
            val alreadyAuthoritative = currentSnap.dedupEntries.containsKey(dedupKey) || store.get(eventId) != null
            val effectiveSounded = if (alreadyAuthoritative) false else sounded

            val upsertResult = board.upsert(eventId, sounded = effectiveSounded)
            if (upsertResult.collapsedId != null) {
                store.remove(upsertResult.collapsedId)
            }

            val nextBoardSnapshot = ImmutableBoardState(
                fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
                collapsedIds = board.collapsedIds(),
                freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                    .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
            )
            val nextClass = currentSnap.classificationProvenance + (eventId to frameClassification)

            _snapshot.value = currentSnap.copy(
                boardState = nextBoardSnapshot,
                activeAlerts = store.alerts.value,
                classificationProvenance = Collections.unmodifiableMap(nextClass),
            )

            val muted = _snapshot.value.isMuted(eventId)
            Pair(effectiveSounded && !muted, collectUnsatisfiedCancelSlotIdsLocked())
        }
        for (slotId in slotsToWake) {
            wakeSlotDrainerSafe(slotId)
        }
        return shouldSound
    }

    /**
     * Stands down an event by identity or blank ID (CKPT-T04-058 D1 / D20 / B2-A).
     */
    fun standDown(
        standDownEventId: String = "",
        eventState: EventState? = null,
    ): ActiveAlertBoard.StandDownResult = synchronized(coordinatorLock) {
        try {
            val snap = clock.snapshot()
            val currentSnap = _snapshot.value
            val allLiveIds = (
                board.fullEntries().map { it.eventId } +
                    board.collapsedIds() +
                    currentSnap.activeAlerts.keys
                ).toSet()

            val targetId = if (standDownEventId.isNotBlank()) {
                standDownEventId
            } else {
                when (allLiveIds.size) {
                    1 -> allLiveIds.first()
                    else -> ""
                }
            }

            val wasInStore = targetId.isNotBlank() && store.get(targetId) != null
            val wasInPendingFallback = targetId.isNotBlank() && currentSnap.pendingFallbackAlerts.containsKey(targetId)

            val classification = currentSnap.classificationProvenance[targetId]
                ?: currentSnap.activeAlerts[targetId]?.let {
                    if (it.isTest) IncomingFrameClassification.TEST else IncomingFrameClassification.REAL
                }
                ?: currentSnap.pendingFallbackAlerts[targetId]?.classification
                ?: IncomingFrameClassification.REAL

            if (targetId.isNotBlank()) {
                val putResult = storage.recordTerminalLocked(targetId, classification)
                if (putResult is PutResult.Evicted) {
                    trackedTerminalIds.remove(putResult.evicted.eventId)
                }
                trackedTerminalIds.add(targetId)
            }

            val rawBoardResult = if (standDownEventId.isBlank()) {
                when {
                    allLiveIds.isEmpty() ->
                        ActiveAlertBoard.StandDownResult(emptyList(), board.selectedId(), false)
                    allLiveIds.size == 1 -> {
                        val singleOnBoard = board.standDown(targetId)
                        ActiveAlertBoard.StandDownResult(
                            cancelledNotificationIds = singleOnBoard.cancelledNotificationIds,
                            promotedId = singleOnBoard.promotedId,
                            removedAny = true,
                        )
                    }
                    else -> {
                        logDebugSafe("blank stand-down ignored; several events live")
                        ActiveAlertBoard.StandDownResult(emptyList(), board.selectedId(), false)
                    }
                }
            } else {
                board.standDown(standDownEventId)
            }

            val boardResult = if (!rawBoardResult.removedAny && (wasInStore || wasInPendingFallback)) {
                rawBoardResult.copy(removedAny = true)
            } else {
                rawBoardResult
            }

            val nextTerminalIds = pruneAndSnapshotTerminalIdsLocked(snap)
            val wakeSlotIds = mutableListOf<Int>()

            if (boardResult.removedAny || targetId.isNotBlank()) {
                if (targetId.isNotBlank()) {
                    // Remove ONLY targetId from store so unrelated active B2-A alerts (which have no board slot) remain intact
                    store.remove(targetId)
                }

                val nextBoardSnapshot = ImmutableBoardState(
                    fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
                    collapsedIds = board.collapsedIds(),
                    freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                        .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
                )

                val nextSlotCommands = currentSnap.slotCommands.toMutableMap()
                for (nid in boardResult.cancelledNotificationIds) {
                    val gen = ++nextSlotGeneration
                    nextSlotCommands[nid] = SlotCommandMeta.CancelMeta(nid, gen)
                    slotPreparedNotifications.remove(nid)
                    wakeSlotIds.add(nid)
                }

                val nextMutedSet = if (targetId.isNotBlank() && currentSnap.mutedEventIds.contains(targetId)) {
                    Collections.unmodifiableSet(LinkedHashSet(currentSnap.mutedEventIds - targetId))
                } else {
                    currentSnap.mutedEventIds
                }

                _snapshot.value = currentSnap.copy(
                    boardState = nextBoardSnapshot,
                    activeAlerts = store.alerts.value,
                    pendingFallbackAlerts = if (targetId.isNotBlank()) Collections.unmodifiableMap(currentSnap.pendingFallbackAlerts - targetId) else currentSnap.pendingFallbackAlerts,
                    slotCommands = Collections.unmodifiableMap(nextSlotCommands),
                    terminalEventIds = nextTerminalIds,
                    mutedEventIds = nextMutedSet,
                )
            } else if (nextTerminalIds != currentSnap.terminalEventIds) {
                _snapshot.value = currentSnap.copy(terminalEventIds = nextTerminalIds)
            }

            reconcileWithStorageIfNeededLocked(snap)
            scheduleBoundedPersistenceLocked(snap)

            val allWakeSlots = (wakeSlotIds + collectUnsatisfiedCancelSlotIdsLocked()).distinct()
            for (nid in allWakeSlots) {
                wakeSlotDrainerSafe(nid)
            }
            boardResult
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        }
    }

    /**
     * B2-A Presentation Acknowledgment with exact 3-tuple match and dual-verify idempotency.
     */
    fun acknowledgeInAppPresentation(
        eventId: String,
        expectedRevision: Int,
        expectedSemanticRank: Int,
    ): FallbackAckResult {
        try {
            return synchronized(coordinatorLock) {
                if (eventId.isBlank()) return@synchronized FallbackAckResult.RejectedExpiredEvictedOrTerminal
                val snap = clock.snapshot()
                val current = _snapshot.value

                val prunedPending = prunePendingFallbacksPure(current.pendingFallbackAlerts, snap)
                if (storage.isTerminalLocked(eventId, snap)) {
                    trackedTerminalIds.add(eventId)
                }
                val terminalIdsNow = pruneAndSnapshotTerminalIdsLocked(snap)

                if (storage.isTerminalLocked(eventId, snap)) {
                    val cleanedPending = Collections.unmodifiableMap(prunedPending - eventId)
                    if (cleanedPending != current.pendingFallbackAlerts || terminalIdsNow != current.terminalEventIds) {
                        _snapshot.value = current.copy(
                            pendingFallbackAlerts = cleanedPending,
                            terminalEventIds = terminalIdsNow,
                        )
                    }
                    return@synchronized FallbackAckResult.RejectedExpiredEvictedOrTerminal
                }

                if (expectedRevision <= 0 || expectedSemanticRank <= 0) {
                    if (prunedPending != current.pendingFallbackAlerts || terminalIdsNow != current.terminalEventIds) {
                        _snapshot.value = current.copy(
                            pendingFallbackAlerts = Collections.unmodifiableMap(prunedPending),
                            terminalEventIds = terminalIdsNow,
                        )
                    }
                    return@synchronized FallbackAckResult.RejectedStaleOrMismatched(current.activeAlerts[eventId])
                }

                val pendingEntry = prunedPending[eventId]
                if (pendingEntry == null) {
                    if (prunedPending != current.pendingFallbackAlerts || terminalIdsNow != current.terminalEventIds) {
                        _snapshot.value = current.copy(
                            pendingFallbackAlerts = Collections.unmodifiableMap(prunedPending),
                            terminalEventIds = terminalIdsNow,
                        )
                    }
                    val active = isConsistentlyCommittedExact(_snapshot.value, eventId, expectedRevision, expectedSemanticRank)
                    return@synchronized when {
                        active != null -> FallbackAckResult.AlreadyCommittedExact(active)
                        current.activeAlerts[eventId] != null -> FallbackAckResult.RejectedStaleOrMismatched(current.activeAlerts[eventId])
                        else -> FallbackAckResult.RejectedExpiredEvictedOrTerminal
                    }
                }

                val candidate = pendingEntry.acceptedAlert
                if (
                    candidate.eventId != eventId ||
                    candidate.eventRevision != expectedRevision ||
                    candidate.semanticRank != expectedSemanticRank
                ) {
                    if (prunedPending != current.pendingFallbackAlerts || terminalIdsNow != current.terminalEventIds) {
                        _snapshot.value = current.copy(
                            pendingFallbackAlerts = Collections.unmodifiableMap(prunedPending),
                            terminalEventIds = terminalIdsNow,
                        )
                    }
                    return@synchronized FallbackAckResult.RejectedStaleOrMismatched(current.activeAlerts[eventId])
                }

                val dedupKey = "${AlertType.EARTHQUAKE_ALERT.name}:$eventId"
                val recordedInDedup = dedup.recordEntryLocked(
                    key = dedupKey,
                    timestampMs = snap.elapsedRealtimeMs,
                    revision = candidate.eventRevision,
                    rank = candidate.semanticRank,
                )
                if (!recordedInDedup) {
                    _snapshot.value = current.copy(
                        dedupEntries = snapshotDedupEntriesLocked(),
                        pendingFallbackAlerts = Collections.unmodifiableMap(prunedPending - eventId),
                        terminalEventIds = terminalIdsNow,
                    )
                    val active = isConsistentlyCommittedExact(_snapshot.value, eventId, expectedRevision, expectedSemanticRank)
                    return@synchronized if (active != null) {
                        FallbackAckResult.AlreadyCommittedExact(active)
                    } else {
                        FallbackAckResult.RejectedStaleOrMismatched(current.activeAlerts[eventId])
                    }
                }

                // Commit B2-A inAppOnly presentation (no ActiveAlertBoard slot allocated)
                val nextAlerts = current.activeAlerts + (eventId to candidate)
                val nextClass = current.classificationProvenance + (eventId to pendingEntry.classification)

                store.replaceSnapshotLocked(nextAlerts)

                _snapshot.value = current.copy(
                    dedupEntries = snapshotDedupEntriesLocked(),
                    activeAlerts = Collections.unmodifiableMap(nextAlerts),
                    classificationProvenance = Collections.unmodifiableMap(nextClass),
                    pendingFallbackAlerts = Collections.unmodifiableMap(prunedPending - eventId),
                    terminalEventIds = terminalIdsNow,
                )
                FallbackAckResult.CommittedPending(candidate)
            }
        } finally {
            retryPendingSlotCancels()
        }
    }

    private fun isConsistentlyCommittedExact(
        snapshot: CoordinatorSnapshot,
        eventId: String,
        expectedRevision: Int,
        expectedSemanticRank: Int,
    ): AcceptedAlert? {
        val active = snapshot.activeAlerts[eventId] ?: return null
        val dedupKey = "${AlertType.EARTHQUAKE_ALERT.name}:$eventId"
        val dedup = snapshot.dedupEntries[dedupKey] ?: return null
        val provenance = snapshot.classificationProvenance[eventId] ?: return null

        val activeMatches = active.eventId == eventId &&
            active.eventRevision == expectedRevision &&
            active.semanticRank == expectedSemanticRank
        val dedupMatches = dedup.revision == expectedRevision && dedup.rank == expectedSemanticRank
        val provenanceConsistent = if (!active.isTest) {
            provenance == IncomingFrameClassification.REAL
        } else {
            provenance == IncomingFrameClassification.TEST || provenance == IncomingFrameClassification.REAL
        }
        return if (activeMatches && dedupMatches && provenanceConsistent) active else null
    }

    /**
     * Top-level alert raise pipeline orchestrating D5 preparation bounds, exact cache matching,
     * lock-free commit selection, and B2-A fallback (CKPT-T04-058 D1 / D5 / D7 / B2-A).
     */
    fun admitAndPrepareAlert(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
        onCountingProbe: ((pendingIntentCalls: Int, notificationBuildCalls: Int, prepAttempts: Int) -> Unit)? = null,
    ): Boolean {
        if (message.eventId.isBlank() || !decision.shouldAlarm) return false
        ensureHydratedBeforeAdmission()
        WarningNotifier.ensureChannel(context, lang)

        val canUseFullScreen = frameworkAdapter.canUseFullScreenIntent(context)
        val canPost = frameworkAdapter.canPost(context)
        if (!canPost) {
            logWarnSafe("POST_NOTIFICATIONS not granted; alert cannot be shown")
            return false
        }

        var preparationAttempts = 0
        val pendingIntentCallCount = AtomicInteger(0)
        val notificationBuildCallCount = AtomicInteger(0)
        var exceptionFallbackUsed = false
        val prebuiltCache = LinkedHashMap<PrebuiltKey, CachedBuild>()

        try {
            for (passIndex in 1..MAX_CONTENTION_PASSES) {
                val preview = synchronized(coordinatorLock) {
                    evaluateAuthoritativeTargetUnderLock(message, decision)
                } ?: return false

                val key = PrebuiltKey(
                    eventId = message.eventId,
                    notificationId = preview.notificationId,
                    isUpdate = preview.isUpdate,
                    isTest = message.isTest,
                    isLocalWarning = message.trustedLocal,
                )
                val cached = prebuiltCache[key]

                val cacheHit = cached != null &&
                    verifyCachedBuildMatchesEventAndD7(cached, message, preview.notificationId, preview.isUpdate) &&
                    ((cached.quality == BuildQuality.FULL && cached.extraActiveCount == preview.extraActiveCount) ||
                        cached.quality == BuildQuality.MINIMAL)

                if (!cacheHit) {
                    if (
                        preparationAttempts >= MAX_PREPARATION_ATTEMPTS ||
                        pendingIntentCallCount.get() >= MAX_PENDING_INTENT_CALLS ||
                        notificationBuildCallCount.get() >= MAX_NOTIFICATION_BUILD_CALLS
                    ) {
                        break
                    }

                    if (!exceptionFallbackUsed) {
                        preparationAttempts++
                        var failedBeforePendingIntent = false
                        var failedInsidePendingIntent = false
                        try {
                            val fullIntent = try {
                                frameworkAdapter.createWarningIntent(
                                    context = context,
                                    eventId = message.eventId,
                                    intensityValue = message.intensityValueLabel(lang.locale()),
                                    locationName = message.locationName,
                                    distanceKm = decision.distanceKm?.roundToInt(),
                                    isTest = message.isTest,
                                    isLocalWarning = message.trustedLocal,
                                    activeCount = preview.extraActiveCount,
                                    langTag = lang.tag,
                                    eventRevision = message.eventRevision,
                                    semanticRank = AlertDedup.semanticRank(message),
                                )
                            } catch (t: RuntimeException) {
                                failedBeforePendingIntent = true
                                throw t
                            }

                            val fullD7Meta = frameworkAdapter.validateIntentD7Extras(
                                intent = fullIntent,
                                expectedEventId = message.eventId,
                                expectedIsTest = message.isTest,
                                expectedIsLocalWarning = message.trustedLocal,
                            )

                            val fullPi = try {
                                val piCount = pendingIntentCallCount.incrementAndGet()
                                check(piCount <= MAX_PENDING_INTENT_CALLS) { "Exceeded MAX_PENDING_INTENT_CALLS: $piCount" }
                                frameworkAdapter.createActivityPendingIntent(
                                    context = context,
                                    requestCode = preview.notificationId,
                                    intent = fullIntent,
                                    flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                )
                            } catch (t: RuntimeException) {
                                failedInsidePendingIntent = true
                                throw t
                            }

                            val fullBuilder = configureFullBuilder(message, decision, lang, preview, fullPi, canUseFullScreen)
                            val nbCount = notificationBuildCallCount.incrementAndGet()
                            check(nbCount <= MAX_NOTIFICATION_BUILD_CALLS) { "Exceeded MAX_NOTIFICATION_BUILD_CALLS: $nbCount" }
                            val fullNotification = frameworkAdapter.buildNotification(fullBuilder)

                            storeInPrebuiltCache(
                                cache = prebuiltCache,
                                candidate = CachedBuild(
                                    key = key,
                                    notification = fullNotification,
                                    quality = BuildQuality.FULL,
                                    extraActiveCount = preview.extraActiveCount,
                                    intentMetadata = fullD7Meta,
                                ),
                            )
                        } catch (fullEx: RuntimeException) {
                            onNonFatalError?.invoke("Full notification build failed on pass $passIndex", fullEx)
                            exceptionFallbackUsed = true

                            val alreadyHasFullForKey = prebuiltCache[key]?.quality == BuildQuality.FULL
                            if (
                                !alreadyHasFullForKey &&
                                preparationAttempts < MAX_PREPARATION_ATTEMPTS &&
                                pendingIntentCallCount.get() < MAX_PENDING_INTENT_CALLS &&
                                notificationBuildCallCount.get() < MAX_NOTIFICATION_BUILD_CALLS
                            ) {
                                preparationAttempts++
                                try {
                                    val minIntent = frameworkAdapter.createMinimalFallbackIntent(
                                        context = context,
                                        eventId = message.eventId,
                                        isTest = message.isTest,
                                        isLocalWarning = message.trustedLocal,
                                        eventRevision = message.eventRevision,
                                        semanticRank = AlertDedup.semanticRank(message),
                                    )
                                    val minD7Meta = frameworkAdapter.validateIntentD7Extras(
                                        intent = minIntent,
                                        expectedEventId = message.eventId,
                                        expectedIsTest = message.isTest,
                                        expectedIsLocalWarning = message.trustedLocal,
                                    )
                                    val piCount = pendingIntentCallCount.incrementAndGet()
                                    check(piCount <= MAX_PENDING_INTENT_CALLS) { "Exceeded MAX_PENDING_INTENT_CALLS: $piCount" }
                                    val minPi = frameworkAdapter.createActivityPendingIntent(
                                        context = context,
                                        requestCode = preview.notificationId,
                                        intent = minIntent,
                                        flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                    )
                                    val minBuilder = configureMinimalBuilder(message, preview, minPi, canUseFullScreen)
                                    val nbCount = notificationBuildCallCount.incrementAndGet()
                                    check(nbCount <= MAX_NOTIFICATION_BUILD_CALLS) { "Exceeded MAX_NOTIFICATION_BUILD_CALLS: $nbCount" }
                                    val minNotification = frameworkAdapter.buildNotification(minBuilder)

                                    storeInPrebuiltCache(
                                        cache = prebuiltCache,
                                        candidate = CachedBuild(
                                            key = key,
                                            notification = minNotification,
                                            quality = BuildQuality.MINIMAL,
                                            extraActiveCount = preview.extraActiveCount,
                                            intentMetadata = minD7Meta,
                                        ),
                                    )
                                } catch (minEx: RuntimeException) {
                                    onNonFatalError?.invoke("Minimal fallback notification build failed", minEx)
                                    break
                                }
                            } else if (!alreadyHasFullForKey) {
                                break
                            }
                        }
                    } else {
                        // exceptionFallbackUsed == true
                        if (cached == null && pendingIntentCallCount.get() < MAX_PENDING_INTENT_CALLS && notificationBuildCallCount.get() < MAX_NOTIFICATION_BUILD_CALLS) {
                            preparationAttempts++
                            try {
                                val minIntent = frameworkAdapter.createMinimalFallbackIntent(
                                    context = context,
                                    eventId = message.eventId,
                                    isTest = message.isTest,
                                    isLocalWarning = message.trustedLocal,
                                    eventRevision = message.eventRevision,
                                    semanticRank = AlertDedup.semanticRank(message),
                                )
                                val minD7Meta = frameworkAdapter.validateIntentD7Extras(
                                    intent = minIntent,
                                    expectedEventId = message.eventId,
                                    expectedIsTest = message.isTest,
                                    expectedIsLocalWarning = message.trustedLocal,
                                )
                                val piCount = pendingIntentCallCount.incrementAndGet()
                                check(piCount <= MAX_PENDING_INTENT_CALLS) { "Exceeded MAX_PENDING_INTENT_CALLS: $piCount" }
                                val minPi = frameworkAdapter.createActivityPendingIntent(
                                    context = context,
                                    requestCode = preview.notificationId,
                                    intent = minIntent,
                                    flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                                )
                                val minBuilder = configureMinimalBuilder(message, preview, minPi, canUseFullScreen)
                                val nbCount = notificationBuildCallCount.incrementAndGet()
                                check(nbCount <= MAX_NOTIFICATION_BUILD_CALLS) { "Exceeded MAX_NOTIFICATION_BUILD_CALLS: $nbCount" }
                                val minNotification = frameworkAdapter.buildNotification(minBuilder)

                                storeInPrebuiltCache(
                                    cache = prebuiltCache,
                                    candidate = CachedBuild(
                                        key = key,
                                        notification = minNotification,
                                        quality = BuildQuality.MINIMAL,
                                        extraActiveCount = preview.extraActiveCount,
                                        intentMetadata = minD7Meta,
                                    ),
                                )
                            } catch (minEx: RuntimeException) {
                                onNonFatalError?.invoke("Minimal fallback notification build failed on pass $passIndex", minEx)
                                break
                            }
                        }
                    }
                }

                // In-loop exact commit attempt
                val committedInLoop = synchronized(coordinatorLock) {
                    tryCommitIfTargetMatchesUnderLock(message, decision, lang, prebuiltCache)
                }
                when (committedInLoop) {
                    CommitOutcome.REJECTED -> return false
                    CommitOutcome.COMMITTED_POSTED -> return true
                    CommitOutcome.RETRY_CONTENTION -> continue
                }
            }

            // Loop exited: final commitExhaustedUnderLock
            val commitExhaustedResult = synchronized(coordinatorLock) {
                commitExhaustedUnderLock(message, decision, lang, prebuiltCache)
            }

            return when (commitExhaustedResult) {
                CommitExhaustedOutcome.COMMITTED_POSTED -> true
                CommitExhaustedOutcome.REJECTED -> false
                CommitExhaustedOutcome.STAGED_B2A_FALLBACK -> {
                    // Best-effort WarningActivity launch outside coordinatorLock
                    val fallbackIntent = frameworkAdapter.createMinimalFallbackIntent(
                        context = context,
                        eventId = message.eventId,
                        isTest = message.isTest,
                        isLocalWarning = message.trustedLocal,
                        eventRevision = message.eventRevision,
                        semanticRank = AlertDedup.semanticRank(message),
                    )
                    try {
                        frameworkAdapter.launchActivityDirect(context, fallbackIntent)
                    } catch (t: RuntimeException) {
                        onNonFatalError?.invoke("Best-effort WarningActivity fallback launch failed", t)
                    }
                    false
                }
            }
        } finally {
            retryPendingSlotCancels()
            onCountingProbe?.invoke(
                pendingIntentCallCount.get(),
                notificationBuildCallCount.get(),
                preparationAttempts,
            )
        }
    }

    private data class AuthoritativeTarget(
        val notificationId: Int,
        val isUpdate: Boolean,
        val extraActiveCount: Int,
        val frameClassification: IncomingFrameClassification,
    )

    private enum class CommitOutcome {
        REJECTED,
        COMMITTED_POSTED,
        RETRY_CONTENTION,
    }

    private enum class CommitExhaustedOutcome {
        REJECTED,
        COMMITTED_POSTED,
        STAGED_B2A_FALLBACK,
    }

    private fun evaluateAuthoritativeTargetUnderLock(
        message: WsAlertMessage,
        decision: AlertDecision,
    ): AuthoritativeTarget? {
        check(Thread.holdsLock(coordinatorLock))
        if (message.eventId.isBlank() || !decision.shouldAlarm) return null

        val snap = clock.snapshot()
        val nextTerminalIds = pruneAndSnapshotTerminalIdsLocked(snap)
        if (nextTerminalIds != _snapshot.value.terminalEventIds) {
            _snapshot.value = _snapshot.value.copy(terminalEventIds = nextTerminalIds)
        }

        val frameClassification = if (message.isTest) {
            IncomingFrameClassification.TEST
        } else {
            IncomingFrameClassification.REAL
        }
        val existingNotificationId = board.notificationIdFor(message.eventId)
        val authIsUpdate = existingNotificationId != null

        val terminalDecision = storage.evaluateAdmissionLocked(
            eventId = message.eventId,
            frameClassification = frameClassification,
            ownsLiveSlot = authIsUpdate,
        )
        if (terminalDecision == TerminalDecision.REJECTED_TERMINAL) {
            trackedTerminalIds.add(message.eventId)
            val updatedTerminalIds = pruneAndSnapshotTerminalIdsLocked(snap)
            if (updatedTerminalIds != _snapshot.value.terminalEventIds) {
                _snapshot.value = _snapshot.value.copy(terminalEventIds = updatedTerminalIds)
            }
        }
        if (storage.pendingPersistenceCountLocked(snap) > 0) {
            scheduleBoundedPersistenceLocked(snap)
        }
        if (
            terminalDecision != TerminalDecision.PROCEED_NOT_TERMINAL &&
            terminalDecision != TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION
        ) {
            return null
        }
        if (dedup.hasSeen(message)) {
            return null
        }

        val authNotificationId = existingNotificationId ?: board.peekNextNotificationId(message.eventId)
        val authExtraActiveCount = board.previewExtraActiveCountAfterUpsert(message.eventId)
        return AuthoritativeTarget(
            notificationId = authNotificationId,
            isUpdate = authIsUpdate,
            extraActiveCount = authExtraActiveCount,
            frameClassification = frameClassification,
        )
    }

    private fun tryCommitIfTargetMatchesUnderLock(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
        prebuiltCache: Map<PrebuiltKey, CachedBuild>,
    ): CommitOutcome {
        val authTarget = evaluateAuthoritativeTargetUnderLock(message, decision)
            ?: return CommitOutcome.REJECTED

        val authKey = PrebuiltKey(
            eventId = message.eventId,
            notificationId = authTarget.notificationId,
            isUpdate = authTarget.isUpdate,
            isTest = message.isTest,
            isLocalWarning = message.trustedLocal,
        )
        val cached = prebuiltCache[authKey] ?: return CommitOutcome.RETRY_CONTENTION

        if (!verifyCachedBuildMatchesEventAndD7(cached, message, authTarget.notificationId, authTarget.isUpdate)) {
            return CommitOutcome.RETRY_CONTENTION
        }

        val extraCountMatches = (cached.quality == BuildQuality.MINIMAL) ||
            (cached.extraActiveCount == authTarget.extraActiveCount)
        if (!extraCountMatches) {
            return CommitOutcome.RETRY_CONTENTION
        }

        commitPostedBranchUnderLock(message, decision, lang, authTarget, cached)
        return CommitOutcome.COMMITTED_POSTED
    }

    private fun commitExhaustedUnderLock(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
        prebuiltCache: Map<PrebuiltKey, CachedBuild>,
    ): CommitExhaustedOutcome {
        val authTarget = evaluateAuthoritativeTargetUnderLock(message, decision)
            ?: return CommitExhaustedOutcome.REJECTED

        val authKey = PrebuiltKey(
            eventId = message.eventId,
            notificationId = authTarget.notificationId,
            isUpdate = authTarget.isUpdate,
            isTest = message.isTest,
            isLocalWarning = message.trustedLocal,
        )
        val selectedBuild = prebuiltCache[authKey]?.takeIf {
            verifyCachedBuildMatchesEventAndD7(it, message, authTarget.notificationId, authTarget.isUpdate)
        }

        if (selectedBuild != null) {
            commitPostedBranchUnderLock(message, decision, lang, authTarget, selectedBuild)
            return CommitExhaustedOutcome.COMMITTED_POSTED
        }

        // Branch B: PREPARATION_EXHAUSTED
        val currentSnap = _snapshot.value
        val nextClass = currentSnap.classificationProvenance + (message.eventId to authTarget.frameClassification)

        if (authTarget.isUpdate) {
            // Case B1: Event already owns a live slot on ActiveAlertBoard
            val acceptedAlert = buildAcceptedAlert(message, decision, lang)
            dedup.markIfNewAfterGate(message, decision.shouldAlarm)
            store.record(acceptedAlert)

            _snapshot.value = currentSnap.copy(
                dedupEntries = snapshotDedupEntriesLocked(),
                activeAlerts = store.alerts.value,
                classificationProvenance = Collections.unmodifiableMap(nextClass),
            )
            return CommitExhaustedOutcome.COMMITTED_POSTED
        }

        // Case B2-A: Stage in pendingFallbackAlerts without allocating board slot
        val snap = clock.snapshot()
        val acceptedAlert = buildAcceptedAlert(message, decision, lang)
        val fallbackDeadline = DeadlineRecord(
            bootCount = snap.bootCount,
            elapsedAtWriteMs = snap.elapsedRealtimeMs,
            elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, PENDING_FALLBACK_TTL_MS),
            carryUsed = true,
        )
        val fallbackEntry = PendingFallbackEntry(
            acceptedAlert = acceptedAlert,
            classification = authTarget.frameClassification,
            deadline = fallbackDeadline,
        )

        val updatedPending = prunePendingFallbacksPure(currentSnap.pendingFallbackAlerts, snap).toMutableMap()
        if (updatedPending.size >= MAX_PENDING_FALLBACK_ALERTS && !updatedPending.containsKey(message.eventId)) {
            val oldest = updatedPending.keys.firstOrNull()
            if (oldest != null) updatedPending.remove(oldest)
        }
        updatedPending[message.eventId] = fallbackEntry

        _snapshot.value = currentSnap.copy(
            classificationProvenance = Collections.unmodifiableMap(nextClass),
            pendingFallbackAlerts = Collections.unmodifiableMap(updatedPending),
        )

        onNonFatalError?.invoke(
            "PREPARATION_EXHAUSTED for event=${message.eventId} target=(${authTarget.notificationId}, isUpdate=false); staging B2-A fallback",
            IllegalStateException("No matching prebuilt notification in cache after preparation exhaustion"),
        )
        return CommitExhaustedOutcome.STAGED_B2A_FALLBACK
    }

    private fun commitPostedBranchUnderLock(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
        authTarget: AuthoritativeTarget,
        selectedBuild: CachedBuild,
    ) {
        check(Thread.holdsLock(coordinatorLock))
        val currentSnap = _snapshot.value

        val acceptedAlert = buildAcceptedAlert(message, decision, lang)

        val upsertResult = board.upsert(message.eventId, sounded = false)
        dedup.markIfNewAfterGate(message, decision.shouldAlarm)
        store.record(acceptedAlert)
        if (upsertResult.collapsedId != null) {
            store.remove(upsertResult.collapsedId)
        }

        val nextBoardSnapshot = ImmutableBoardState(
            fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
            collapsedIds = board.collapsedIds(),
            freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
        )

        val nextClass = currentSnap.classificationProvenance + (message.eventId to authTarget.frameClassification)
        val nextPending = if (currentSnap.pendingFallbackAlerts.containsKey(message.eventId)) {
            currentSnap.pendingFallbackAlerts - message.eventId
        } else {
            currentSnap.pendingFallbackAlerts
        }

        val wakeSlotIds = mutableListOf<Int>()
        val nextSlotCommands = currentSnap.slotCommands.toMutableMap()
        for (nid in upsertResult.cancelNotificationIds) {
            val gen = ++nextSlotGeneration
            nextSlotCommands[nid] = SlotCommandMeta.CancelMeta(nid, gen)
            slotPreparedNotifications.remove(nid)
            wakeSlotIds.add(nid)
        }

        val postGen = ++nextSlotGeneration
        nextSlotCommands[upsertResult.notificationId] = SlotCommandMeta.PostMeta(upsertResult.notificationId, postGen, message.eventId)
        slotPreparedNotifications[upsertResult.notificationId] = PreparedSlotNotification(
            generation = postGen,
            eventId = message.eventId,
            notification = selectedBuild.notification,
            message = message,
            decision = decision,
            lang = lang,
        )
        wakeSlotIds.add(upsertResult.notificationId)

        _snapshot.value = currentSnap.copy(
            boardState = nextBoardSnapshot,
            dedupEntries = snapshotDedupEntriesLocked(),
            activeAlerts = store.alerts.value,
            classificationProvenance = Collections.unmodifiableMap(nextClass),
            pendingFallbackAlerts = Collections.unmodifiableMap(nextPending),
            slotCommands = Collections.unmodifiableMap(nextSlotCommands),
        )

        for (nid in wakeSlotIds) {
            wakeSlotDrainerSafe(nid)
        }

        if (upsertResult.collapsedId != null) {
            logInfoSafe(RaiseOutcomeLog.collapsedIntoCount(upsertResult.collapsedId))
        }
        if (upsertResult.supersededIds.isNotEmpty()) {
            logInfoSafe(RaiseOutcomeLog.superseded(message.eventId, upsertResult.supersededIds))
        }
    }

    private fun verifyCachedBuildMatchesEventAndD7(
        build: CachedBuild,
        message: WsAlertMessage,
        authNotificationId: Int,
        authIsUpdate: Boolean,
    ): Boolean {
        if (message.eventId.isBlank()) return false
        if (build.key.eventId != message.eventId) return false
        if (build.key.notificationId != authNotificationId) return false
        if (build.key.isUpdate != authIsUpdate) return false
        if (build.key.isTest != message.isTest) return false
        if (build.key.isLocalWarning != message.trustedLocal) return false
        if (build.intentMetadata.eventId != message.eventId) return false
        if (build.intentMetadata.isTest != message.isTest) return false
        if (build.intentMetadata.isLocalWarning != message.trustedLocal) return false
        return true
    }

    private fun storeInPrebuiltCache(
        cache: MutableMap<PrebuiltKey, CachedBuild>,
        candidate: CachedBuild,
    ) {
        val existing = cache[candidate.key]
        if (existing == null || existing.quality == BuildQuality.MINIMAL || candidate.quality == BuildQuality.FULL) {
            cache[candidate.key] = candidate
        }
    }

    private fun buildAcceptedAlert(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
    ): AcceptedAlert = AcceptedAlert(
        eventId = message.eventId,
        eventRevision = message.eventRevision,
        semanticRank = AlertDedup.semanticRank(message),
        intensityValue = message.intensityValueLabel(lang.locale()),
        locationName = message.locationName,
        distanceKm = decision.distanceKm?.roundToInt(),
        isTest = message.isTest,
        isLocalWarning = message.trustedLocal,
        lang = lang,
    )

    private fun recordLastAlert(message: WsAlertMessage, decision: AlertDecision, lang: DisplayLanguage) {
        val distanceKm = decision.distanceKm?.roundToInt()
        logInfoSafe(RaiseOutcomeLog.notificationPostedAt(message.eventId, System.currentTimeMillis()))
        val summary = summaryText(message, distanceKm, lang)
        val epochMs = System.currentTimeMillis()
        if (lastAlertRecorder != null) {
            lastAlertRecorder.invoke(summary, epochMs)
        } else {
            try {
                AppSettingsRepository(context).setLastAlert(
                    summary = summary,
                    epochMs = epochMs,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onNonFatalError?.invoke("Could not record last alert in repository", e)
            }
        }
    }

    private fun logInfoSafe(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log in pure JVM unit tests.
        }
    }

    private fun logWarnSafe(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log in pure JVM unit tests.
        }
    }

    private fun logDebugSafe(message: String) {
        try {
            Log.d(TAG, message)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log in pure JVM unit tests.
        }
    }

    private fun summaryText(message: WsAlertMessage, distanceKm: Int?, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) {
            val where = message.locationName.takeIf { it.isNotBlank() } ?: "daerah Anda"
            if (message.isTest) return "Latihan (peringatan uji) di dekat $where"
            val proximity = distanceKm?.let { ", $it km dari Anda" }.orEmpty()
            if (message.trustedLocal) return "Peringatan Lokal di dekat $where$proximity (Admin Node)"
            return "Intensitas ${message.mmi} di dekat $where$proximity"
        }
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "your area"
        if (message.isTest) return "Drill (test alert) near $where"
        val proximity = distanceKm?.let { ", $it km away" }.orEmpty()
        if (message.trustedLocal) return "Local Warning near $where$proximity (Admin Node)"
        return "Intensity ${message.mmi} near $where$proximity"
    }

    private fun configureFullBuilder(
        message: WsAlertMessage,
        decision: AlertDecision,
        lang: DisplayLanguage,
        preview: AuthoritativeTarget,
        fullPi: PendingIntent,
        canUseFullScreen: Boolean,
    ): NotificationCompat.Builder {
        val distanceKm = decision.distanceKm?.roundToInt()
        val builder = NotificationCompat.Builder(context, WarningNotifier.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_small)
            .setContentTitle(alertTitle(message, lang))
            .setContentText(bodyText(message, distanceKm, lang))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullPi)
            .setOnlyAlertOnce(preview.isUpdate)

        if (!preview.isUpdate && canUseFullScreen) {
            builder.setFullScreenIntent(fullPi, true)
        }
        return builder
    }

    private fun configureMinimalBuilder(
        message: WsAlertMessage,
        preview: AuthoritativeTarget,
        minPi: PendingIntent,
        canUseFullScreen: Boolean,
    ): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, WarningNotifier.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_small)
            .setContentTitle(if (message.isTest) "TEST - earthquake drill" else "Earthquake detected")
            .setContentText("Open QuakeAlert")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(minPi)
            .setOnlyAlertOnce(preview.isUpdate)

        if (!preview.isUpdate && canUseFullScreen) {
            builder.setFullScreenIntent(minPi, true)
        }
        return builder
    }

    private fun alertTitle(message: WsAlertMessage, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) {
            if (message.isTest) return "UJI - latihan gempa bumi"
            if (message.trustedLocal) return "Peringatan Lokal"
            return "Gempa bumi terdeteksi"
        }
        if (message.isTest) return "TEST - earthquake drill"
        if (message.trustedLocal) return "Local Warning"
        return "Earthquake detected"
    }

    private fun bodyText(message: WsAlertMessage, distanceKm: Int?, lang: DisplayLanguage): String {
        if (lang == DisplayLanguage.ID) {
            val where = message.locationName.takeIf { it.isNotBlank() } ?: "daerah Anda"
            val proximity = distanceKm?.let { "$it km dari Anda" } ?: "jarak tidak diketahui"
            if (message.trustedLocal) return "Peringatan Lokal di dekat $where ($proximity). Sumber: Admin Node. Menunduk, lindungi kepala, berpegangan."
            return "Intensitas ${message.mmi} di dekat $where ($proximity). Menunduk, lindungi kepala, berpegangan."
        }
        val where = message.locationName.takeIf { it.isNotBlank() } ?: "your area"
        val proximity = distanceKm?.let { "$it km away" } ?: "distance unknown"
        if (message.trustedLocal) return "Local Warning near $where ($proximity). Source: Admin Node. Drop, cover, hold on."
        return "Intensity ${message.mmi} near $where ($proximity). Drop, cover, hold on."
    }

    // --- D1 Slot Drainer Machinery -------------------------------------------

    private fun wakeSlotDrainerSafe(slotId: Int) {
        try {
            val channelToSignal: Channel<Unit> = synchronized(coordinatorLock) {
                val existing = drainerHandles[slotId]
                if (existing == null || !existing.job.isActive || existing.channel.isClosedForSend) {
                    spawnSlotDrainerLocked(slotId).channel
                } else {
                    existing.channel
                }
            }
            val result = channelToSignal.trySend(Unit)
            if (result.isFailure || result.isClosed) {
                synchronized(coordinatorLock) {
                    spawnSlotDrainerLocked(slotId).channel.trySend(Unit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            onNonFatalError?.invoke("Failed to wake slot drainer for slot $slotId", e)
            synchronized(coordinatorLock) {
                spawnSlotDrainerLocked(slotId).channel.trySend(Unit)
            }
        }
    }

    private fun collectUnsatisfiedCancelSlotIdsLocked(): List<Int> {
        check(Thread.holdsLock(coordinatorLock))
        val pendingSlots = mutableListOf<Int>()
        for ((slotId, cmd) in _snapshot.value.slotCommands) {
            if (cmd is SlotCommandMeta.CancelMeta) {
                val lastGen = lastDispatchedGeneration[slotId] ?: 0L
                if (cmd.generation > lastGen) {
                    pendingSlots.add(slotId)
                }
            }
        }
        return pendingSlots
    }

    /**
     * Wakes any slot drainer that still holds an unsatisfied [SlotCommandMeta.CancelMeta]
     * so an exhausted cancel is retried on subsequent eligible lifecycle wakes (CKPT-T04-058 C3).
     */
    fun retryPendingSlotCancels() {
        val slotsToWake = synchronized(coordinatorLock) {
            collectUnsatisfiedCancelSlotIdsLocked()
        }
        for (slotId in slotsToWake) {
            wakeSlotDrainerSafe(slotId)
        }
    }

    private fun spawnSlotDrainerLocked(slotId: Int): SlotDrainerHandle {
        check(Thread.holdsLock(coordinatorLock))
        drainerHandles[slotId]?.job?.cancel()
        val newChannel = Channel<Unit>(Channel.CONFLATED)
        newChannel.trySend(Unit)
        val newJob = scope.launch(drainerDispatcher) {
            runSlotDrainerLoop(slotId, newChannel)
        }
        return SlotDrainerHandle(slotId, newChannel, newJob).also {
            drainerHandles[slotId] = it
        }
    }

    private suspend fun runSlotDrainerLoop(slotId: Int, channel: Channel<Unit>) {
        while (currentCoroutineContext().isActive) {
            try {
                while (currentCoroutineContext().isActive) {
                    val nextWork = synchronized(coordinatorLock) {
                        val cmd = _snapshot.value.slotCommands[slotId] ?: return@synchronized null
                        val lastGen = lastDispatchedGeneration[slotId] ?: 0L
                        if (cmd.generation <= lastGen) return@synchronized null
                        when (cmd) {
                            is SlotCommandMeta.PostMeta -> {
                                if (storage.isTerminalLocked(cmd.eventId)) {
                                    lastDispatchedGeneration[slotId] = cmd.generation
                                    null
                                } else {
                                    val prepared = slotPreparedNotifications[slotId]
                                    if (prepared == null || prepared.generation != cmd.generation) {
                                        lastDispatchedGeneration[slotId] = cmd.generation
                                        null
                                    } else {
                                        DrainerWork.Post(
                                            notificationId = cmd.notificationId,
                                            generation = cmd.generation,
                                            eventId = cmd.eventId,
                                            notification = prepared.notification,
                                            message = prepared.message,
                                            decision = prepared.decision,
                                            lang = prepared.lang,
                                        )
                                    }
                                }
                            }
                            is SlotCommandMeta.CancelMeta -> {
                                DrainerWork.Cancel(cmd.notificationId, cmd.generation)
                            }
                        }
                    } ?: break

                    val completedOrSuperseded = executeDrainerWorkItem(nextWork)
                    if (!completedOrSuperseded) {
                        // C3/D-1: the Cancel exhausted its 1 initial + 3 retries for this wake pass and remains
                        // unsatisfied (lastDispatchedGeneration is intentionally NOT advanced). Do NOT drain the
                        // conflated channel here: a production wake that arrived during the retry window is a
                        // valid retry signal and must be received below. One pass per wake; the command stays
                        // pending until it succeeds or is superseded by a newer generation.
                        break
                    }
                }
                channel.receive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: Exception) {
                onNonFatalError?.invoke("Unexpected exception in slot drainer loop for slot $slotId", e)
                delay(50L)
            }
        }
    }

    private suspend fun executeDrainerWorkItem(work: DrainerWork): Boolean {
        return when (work) {
            is DrainerWork.Post -> {
                // TOCTOU acknowledged (CKPT-T04-058 D1): in-flight POST may complete across standDown race.
                // Frozen D1 POST behavior: 1 initial attempt + 1 immediate retry on failure.
                var postSucceeded = false
                for (attempt in 1..2) {
                    try {
                        frameworkAdapter.notify(context, work.notificationId, work.notification)
                        postSucceeded = true
                        break
                    } catch (t: RuntimeException) {
                        onNonFatalError?.invoke(
                            "Notification POST IPC attempt $attempt failed for slot ${work.notificationId} gen=${work.generation}",
                            t,
                        )
                    }
                }
                if (postSucceeded) {
                    recordLastAlert(work.message, work.decision, work.lang)
                } else {
                    onNonFatalError?.invoke(
                        "POST_EXHAUSTED after 2 attempts for slot ${work.notificationId} gen=${work.generation}; launching WarningActivity fallback",
                        IllegalStateException("Notification post failed after immediate retry"),
                    )
                    // Preserve committed lifecycle state and perform best-effort WarningActivity launch outside coordinatorLock
                    val isTerminalNow = synchronized(coordinatorLock) {
                        storage.isTerminalLocked(work.eventId)
                    }
                    if (!isTerminalNow) {
                        try {
                            val fallbackIntent = frameworkAdapter.createMinimalFallbackIntent(
                                context = context,
                                eventId = work.message.eventId,
                                isTest = work.message.isTest,
                                isLocalWarning = work.message.trustedLocal,
                                eventRevision = work.message.eventRevision,
                                semanticRank = AlertDedup.semanticRank(work.message),
                            )
                            frameworkAdapter.launchActivityDirect(context, fallbackIntent)
                        } catch (t: RuntimeException) {
                            onNonFatalError?.invoke(
                                "Best-effort WarningActivity fallback launch after POST failure failed",
                                t,
                            )
                        }
                    }
                }
                synchronized(coordinatorLock) {
                    lastDispatchedGeneration[work.notificationId] = work.generation
                }
                true
            }
            is DrainerWork.Cancel -> {
                // 1 initial attempt + up to 3 retries with 1000 ms delay (CANCEL_RETRY_DELAY_MS = 1_000L)
                var cancelSucceeded = false
                var abortedByNewerGeneration = false
                var attempts = 0
                while (attempts <= MAX_CANCEL_RETRIES && !cancelSucceeded && currentCoroutineContext().isActive) {
                    attempts++
                    try {
                        frameworkAdapter.cancel(context, work.notificationId)
                        cancelSucceeded = true
                    } catch (t: RuntimeException) {
                        onNonFatalError?.invoke(
                            "Notification CANCEL IPC attempt $attempts failed for slot ${work.notificationId} gen=${work.generation}",
                            t
                        )
                        val supersededNow = synchronized(coordinatorLock) {
                            val currentCmd = _snapshot.value.slotCommands[work.notificationId]
                            currentCmd != null && currentCmd.generation > work.generation
                        }
                        if (supersededNow) {
                            abortedByNewerGeneration = true
                            break
                        }
                        if (attempts <= MAX_CANCEL_RETRIES) {
                            delay(CANCEL_RETRY_DELAY_MS)
                            // Slot-vacancy and generation guards:
                            val abortRetry = synchronized(coordinatorLock) {
                                val currentCmd = _snapshot.value.slotCommands[work.notificationId]
                                currentCmd != null && currentCmd.generation > work.generation
                            }
                            if (abortRetry) {
                                abortedByNewerGeneration = true
                                break
                            }
                        }
                    }
                }
                if (cancelSucceeded) {
                    synchronized(coordinatorLock) {
                        val lastGen = lastDispatchedGeneration[work.notificationId] ?: 0L
                        if (work.generation > lastGen) {
                            lastDispatchedGeneration[work.notificationId] = work.generation
                        }
                    }
                    true
                } else if (abortedByNewerGeneration) {
                    true
                } else {
                    onNonFatalError?.invoke(
                        "CANCEL_EXHAUSTED after $attempts attempts for slot ${work.notificationId} gen=${work.generation}",
                        IllegalStateException("Notification cancel exhausted; command retained for retry on next eligible wake")
                    )
                    // C3: Do NOT advance lastDispatchedGeneration[work.notificationId] to work.generation:
                    // the CancelMeta command remains unsatisfied and retryable on a subsequent eligible wake.
                    false
                }
            }
        }
    }

    private fun prunePendingFallbacksPure(
        pending: Map<String, PendingFallbackEntry>,
        snap: ClockSnapshot,
    ): Map<String, PendingFallbackEntry> {
        val filtered = pending.filterValues { entry ->
            normalizeRecord(entry.deadline, snap, PENDING_FALLBACK_TTL_MS) != null &&
                !storage.isTerminalLocked(entry.acceptedAlert.eventId, snap)
        }
        return if (filtered.size == pending.size) pending else filtered
    }

    private fun reconcileWithStorageIfNeededLocked(snap: ClockSnapshot = clock.snapshot()) {
        check(Thread.holdsLock(coordinatorLock))
        val current = _snapshot.value

        val staleActiveIds = current.activeAlerts.keys.filter { storage.isTerminalLocked(it, snap) }
        val staleBoardIds = (current.boardState.fullEntries.keys + current.boardState.collapsedIds)
            .filter { storage.isTerminalLocked(it, snap) }
        val stalePendingIds = current.pendingFallbackAlerts.keys.filter { storage.isTerminalLocked(it, snap) }
        val staleProvenanceIds = current.classificationProvenance.keys.filter { storage.isTerminalLocked(it, snap) }
        val staleProvenanceSet = staleProvenanceIds.toSet()

        trackedTerminalIds.addAll(staleActiveIds)
        trackedTerminalIds.addAll(staleBoardIds)
        trackedTerminalIds.addAll(stalePendingIds)
        trackedTerminalIds.addAll(staleProvenanceIds)
        val nextTerminalIds = pruneAndSnapshotTerminalIdsLocked(snap)

        if (staleActiveIds.isEmpty() && staleBoardIds.isEmpty() && stalePendingIds.isEmpty()) {
            // D-3: prune terminal ids from provenance even when no active/board/pending entry is stale
            // (e.g. after standDown() already removed the event before this reconcile ran).
            if (nextTerminalIds != current.terminalEventIds || staleProvenanceSet.isNotEmpty()) {
                _snapshot.value = current.copy(
                    terminalEventIds = nextTerminalIds,
                    classificationProvenance = if (staleProvenanceSet.isEmpty()) {
                        current.classificationProvenance
                    } else {
                        Collections.unmodifiableMap(
                            current.classificationProvenance.filterKeys { it !in staleProvenanceSet }
                        )
                    },
                )
            }
            return
        }

        val wakeSlotIds = mutableListOf<Int>()
        val nextSlotCommands = current.slotCommands.toMutableMap()
        val staleBoardAndActive = (staleActiveIds + staleBoardIds).distinct()
        for (id in staleBoardAndActive) {
            val boardRes = board.standDown(id)
            store.remove(id)
            for (nid in boardRes.cancelledNotificationIds) {
                val gen = ++nextSlotGeneration
                nextSlotCommands[nid] = SlotCommandMeta.CancelMeta(nid, gen)
                slotPreparedNotifications.remove(nid)
                wakeSlotIds.add(nid)
            }
        }

        val nextBoard = ImmutableBoardState(
            fullEntries = board.fullEntries().associate { it.eventId to BoardSlotSnapshot(it.eventId, it.notificationId, it.sounded, it.muted) },
            collapsedIds = board.collapsedIds(),
            freeIds = (ActiveAlertBoard.BASE_NOTIFICATION_ID until ActiveAlertBoard.BASE_NOTIFICATION_ID + ActiveAlertBoard.MAX_FULL)
                .filter { nid -> board.fullEntries().none { it.notificationId == nid } },
        )

        val allStaleIds = (staleBoardAndActive + stalePendingIds + staleProvenanceIds).toSet()
        val nextMutedSet = if (current.mutedEventIds.any { it in allStaleIds }) {
            Collections.unmodifiableSet(LinkedHashSet(current.mutedEventIds - allStaleIds))
        } else {
            current.mutedEventIds
        }
        val nextProvenance = if (current.classificationProvenance.keys.any { it in allStaleIds }) {
            Collections.unmodifiableMap(
                current.classificationProvenance.filterKeys { it !in allStaleIds }
            )
        } else {
            current.classificationProvenance
        }

        _snapshot.value = current.copy(
            boardState = nextBoard,
            activeAlerts = store.alerts.value,
            pendingFallbackAlerts = Collections.unmodifiableMap(current.pendingFallbackAlerts - stalePendingIds.toSet()),
            slotCommands = Collections.unmodifiableMap(nextSlotCommands),
            terminalEventIds = nextTerminalIds,
            mutedEventIds = nextMutedSet,
            classificationProvenance = nextProvenance,
        )

        for (nid in wakeSlotIds.distinct()) {
            wakeSlotDrainerSafe(nid)
        }
    }

    companion object {
        private const val TAG = "QuakeLifecycle"

        const val MAX_CONTENTION_PASSES = 3
        const val MAX_PREPARATION_ATTEMPTS = 4
        const val MAX_PENDING_INTENT_CALLS = 4
        const val MAX_NOTIFICATION_BUILD_CALLS = 4

        const val MAX_CANCEL_RETRIES = 3
        const val CANCEL_RETRY_DELAY_MS = 1_000L

        const val MAX_PENDING_FALLBACK_ALERTS = 32
        const val PENDING_FALLBACK_TTL_MS = 30_000L

        const val L5_HYDRATION_BUDGET_MS = 500L
        const val L5_PERSISTENCE_BUDGET_MS = 200L
        private const val LATE_HYDRATION_OBSERVE_TIMEOUT_MS = 60_000L
    }
}
