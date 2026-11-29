// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import id.web.quakealert.domain.ClockSnapshot
import id.web.quakealert.domain.ClockSource
import id.web.quakealert.domain.DeadlineRecord
import id.web.quakealert.domain.IncomingFrameClassification
import id.web.quakealert.domain.LedgerStorageState
import id.web.quakealert.domain.MAX_REAL_TOMBSTONES
import id.web.quakealert.domain.MAX_TEST_TOMBSTONES
import id.web.quakealert.domain.PutResult
import id.web.quakealert.domain.TERMINAL_HORIZON_MS
import id.web.quakealert.domain.TombstoneEntry
import id.web.quakealert.domain.TombstonePool
import id.web.quakealert.domain.TombstoneRegistry
import id.web.quakealert.domain.TerminalDecision
import id.web.quakealert.domain.evaluateUnseenAdmissionMatrix
import id.web.quakealert.domain.mergeDeadlineRecords
import id.web.quakealert.domain.normalizeRecord
import id.web.quakealert.domain.saturatingAdd
import java.io.IOException
import java.io.UncheckedIOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Uncommitted terminal tombstone mutation staged in memory under `coordinatorLock`
 * until acknowledged by a successful [DataStore.edit] commit (CKPT-T04-058 D4).
 */
data class PendingTombstone(
    val seq: Long,
    val orderIndex: Long,
    val eventId: String,
    val classification: IncomingFrameClassification,
    val deadline: DeadlineRecord,
)

/**
 * Persistent terminal earthquake ledger coordinating [DataStore] I/O, bounded hydration,
 * non-evicting disk/memory union-merge, cross-pool carry preservation, and
 * [LedgerStorageState] transitions (CKPT-T04-058 D2/D3/D4).
 *
 * Lock-ordering & call-graph invariants:
 * 1. Lock order is strictly `persistenceMutex -> coordinatorLock`.
 * 2. In-memory methods (`*Locked`) must be called while holding [coordinatorLock] and never suspend.
 * 3. Suspending methods ([ensureHydrated], [syncLedgerWithDataStore]) must NEVER be called while
 *    holding [coordinatorLock]; doing so throws [IllegalStateException] immediately.
 *
 * Unavoidable durability limitations (CKPT-T04-058 Residual Risks):
 * - `carryUsed = true` is durable once the hydration [DataStore.edit] atomic file rename completes;
 *   process death (`SIGKILL`) prior to that commit can re-grant one carry on the next startup.
 * - Uncommitted mutations in `pendingPersistenceTombstones` are retried in memory across
 *   `IOException`s, but are lost if the process is killed before [DataStore.edit] completes.
 */
class TerminalLedgerStorage(
    private val dataStore: DataStore<Preferences>,
    private val clock: ClockSource,
    val coordinatorLock: Any = Any(),
    val horizonMs: Long = TERMINAL_HORIZON_MS,
    val realCapacity: Int = MAX_REAL_TOMBSTONES,
    val testCapacity: Int = MAX_TEST_TOMBSTONES,
    private val persistenceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val onNonFatalError: ((String, Throwable) -> Unit)? = null,
) {
    private val registry: TombstoneRegistry = TombstoneRegistry(
        clock = clock,
        horizonMs = horizonMs,
        realPool = TombstonePool(capacity = realCapacity, clock = clock, horizonMs = horizonMs),
        testPool = TombstonePool(capacity = testCapacity, clock = clock, horizonMs = horizonMs),
    )

    private val persistenceMutex = Mutex()

    // Guarded by coordinatorLock
    private val realOrderMap = LinkedHashMap<String, Long>()
    private val testOrderMap = LinkedHashMap<String, Long>()
    private val evictedRealIds = LinkedHashMap<String, Long>()
    private val evictedTestIds = LinkedHashMap<String, Long>()
    private val pendingPersistenceTombstones = LinkedHashMap<String, PendingTombstone>()
    private var nextOrderIndex: Long = 0L
    private var mutationSeq: Long = 0L

    private var partialCorruptDeadline: DeadlineRecord? = null
    private var fileCorruptDeadline: DeadlineRecord? = null
    private var ioDegraded: Boolean = false
    private var hydrationTimedOut: Boolean = false
    private var hydrationCompleted: Boolean = false
    private var activeHydrationDeferred: Deferred<LedgerStorageState>? = null

    /**
     * Evaluates whether [eventId] is currently terminal in either the real or test tombstone pool.
     * Caller must hold [coordinatorLock].
     */
    fun isTerminalLocked(eventId: String, snap: ClockSnapshot = clock.snapshot()): Boolean {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneOrderMapsLocked(snap)
        return registry.realPool.contains(eventId, snap) || registry.testPool.contains(eventId, snap)
    }

    /**
     * Read-only lookup for an active real tombstone entry under [coordinatorLock].
     * Returns an immutable [TombstoneEntry] snapshot or `null` if absent/expired.
     */
    fun getRealEntryLocked(eventId: String, snap: ClockSnapshot = clock.snapshot()): TombstoneEntry? {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneOrderMapsLocked(snap)
        return registry.realPool.get(eventId, snap)
    }

    /**
     * Read-only lookup for an active test tombstone entry under [coordinatorLock].
     * Returns an immutable [TombstoneEntry] snapshot or `null` if absent/expired.
     */
    fun getTestEntryLocked(eventId: String, snap: ClockSnapshot = clock.snapshot()): TombstoneEntry? {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        pruneOrderMapsLocked(snap)
        return registry.testPool.get(eventId, snap)
    }

    fun containsRealLocked(eventId: String, snap: ClockSnapshot = clock.snapshot()): Boolean =
        getRealEntryLocked(eventId, snap) != null

    fun containsTestLocked(eventId: String, snap: ClockSnapshot = clock.snapshot()): Boolean =
        getTestEntryLocked(eventId, snap) != null

    fun realPoolSizeLocked(snap: ClockSnapshot = clock.snapshot()): Int {
        pruneOrderMapsLocked(snap)
        return registry.realPool.size(snap)
    }

    fun testPoolSizeLocked(snap: ClockSnapshot = clock.snapshot()): Int {
        pruneOrderMapsLocked(snap)
        return registry.testPool.size(snap)
    }

    fun isRealSaturatedLocked(snap: ClockSnapshot = clock.snapshot()): Boolean {
        pruneOrderMapsLocked(snap)
        return registry.realPool.isSaturated(snap)
    }

    fun isTestSaturatedLocked(snap: ClockSnapshot = clock.snapshot()): Boolean {
        pruneOrderMapsLocked(snap)
        return registry.testPool.isSaturated(snap)
    }

    fun realSaturationDeadlineMsLocked(snap: ClockSnapshot = clock.snapshot()): Long? {
        pruneOrderMapsLocked(snap)
        return registry.realPool.saturationDeadlineMs(snap)
    }

    fun testSaturationDeadlineMsLocked(snap: ClockSnapshot = clock.snapshot()): Long? {
        pruneOrderMapsLocked(snap)
        return registry.testPool.saturationDeadlineMs(snap)
    }

    fun evictedRealCountLocked(): Int = evictedRealIds.size

    fun evictedTestCountLocked(): Int = evictedTestIds.size

    /**
     * Returns the current [LedgerStorageState] after normalizing any active corruption deadlines
     * at [snap]. Caller must hold [coordinatorLock].
     */
    fun currentStorageStateLocked(snap: ClockSnapshot = clock.snapshot()): LedgerStorageState {
        fileCorruptDeadline = fileCorruptDeadline?.let {
            normalizeRecord(it, snap, registry.horizonMs)
        }
        partialCorruptDeadline = partialCorruptDeadline?.let {
            normalizeRecord(it, snap, registry.horizonMs)
        }
        return when {
            ioDegraded || hydrationTimedOut -> LedgerStorageState.DEGRADED_IO_ERROR
            fileCorruptDeadline != null -> LedgerStorageState.DEGRADED_FILE_CORRUPTION
            partialCorruptDeadline != null -> LedgerStorageState.DEGRADED_PARTIAL_CORRUPTION
            else -> LedgerStorageState.READY
        }
    }

    /**
     * Returns the number of uncommitted tombstones currently staged in `pendingPersistenceTombstones`.
     * Caller must hold [coordinatorLock].
     */
    fun pendingPersistenceCountLocked(snap: ClockSnapshot = clock.snapshot()): Int {
        pruneOrderMapsLocked(snap)
        return pendingPersistenceTombstones.size
    }

    /**
     * Records [eventId] as terminal under [coordinatorLock], enforcing:
     * - Single-pool ownership (`REAL` dominates `TEST`).
     * - Cross-pool monotonic `carryUsed` preservation (`realCarry || testCarry || pendingCarry`).
     * - Staging in `pendingPersistenceTombstones` with a monotonic `mutationSeq`.
     */
    fun recordTerminalLocked(
        eventId: String,
        classification: IncomingFrameClassification,
        onEvictReal: ((TombstoneEntry) -> Unit)? = null,
    ): PutResult {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val snap = clock.snapshot()
        pruneOrderMapsLocked(snap)

        val existingReal = registry.realPool.get(eventId, snap)
        val existingTest = registry.testPool.get(eventId, snap)
        val existingPending = pendingPersistenceTombstones[eventId]?.takeIf {
            normalizeRecord(it.deadline, snap, registry.horizonMs) != null
        }

        val stickyCarry = (existingReal?.deadline?.carryUsed == true) ||
            (existingTest?.deadline?.carryUsed == true) ||
            (existingPending?.deadline?.carryUsed == true)

        val effectiveClassification = if (
            classification == IncomingFrameClassification.REAL ||
            existingReal != null ||
            existingPending?.classification == IncomingFrameClassification.REAL
        ) {
            IncomingFrameClassification.REAL
        } else {
            IncomingFrameClassification.TEST
        }

        val freshDeadline = DeadlineRecord(
            bootCount = snap.bootCount,
            elapsedAtWriteMs = snap.elapsedRealtimeMs,
            elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, registry.horizonMs),
            carryUsed = stickyCarry,
        )

        if (effectiveClassification == IncomingFrameClassification.REAL) {
            val removedTest = if (existingTest != null) {
                registry.testPool.remove(eventId, snap)
            } else {
                null
            }
            val removedTestOrder = testOrderMap.remove(eventId)

            val candidateDeadline = if (removedTest != null) {
                (mergeDeadlineRecords(
                    preferredOnTie = freshDeadline,
                    other = removedTest.deadline,
                    current = snap,
                    horizonMs = registry.horizonMs,
                ) ?: freshDeadline).let { merged ->
                    if (merged.carryUsed == stickyCarry) merged else merged.copy(carryUsed = true)
                }
            } else {
                freshDeadline
            }

            val orderIdx = realOrderMap[eventId] ?: removedTestOrder ?: (++nextOrderIndex)
            evictedRealIds.remove(eventId)
            evictedTestIds.remove(eventId)
            val seq = ++mutationSeq
            val putResult = registry.realPool.put(eventId, candidateDeadline, snap)
            val resultingEntry = when (putResult) {
                is PutResult.Inserted -> putResult.entry
                is PutResult.Updated -> putResult.entry
                is PutResult.Evicted -> {
                    realOrderMap.remove(putResult.evicted.eventId)
                    pendingPersistenceTombstones.remove(putResult.evicted.eventId)
                    evictedRealIds[putResult.evicted.eventId] = seq
                    putResult.inserted
                }
            }
            realOrderMap.putIfAbsent(eventId, orderIdx)
            val finalOrderIdx = realOrderMap[eventId] ?: orderIdx
            pendingPersistenceTombstones[eventId] = PendingTombstone(
                seq = seq,
                orderIndex = finalOrderIdx,
                eventId = eventId,
                classification = IncomingFrameClassification.REAL,
                deadline = resultingEntry.deadline,
            )
            if (putResult is PutResult.Evicted) {
                onEvictReal?.invoke(putResult.evicted)
            }
            return putResult
        } else {
            val orderIdx = testOrderMap[eventId] ?: (++nextOrderIndex)
            evictedTestIds.remove(eventId)
            val seq = ++mutationSeq
            val putResult = registry.testPool.put(eventId, freshDeadline, snap)
            val resultingEntry = when (putResult) {
                is PutResult.Inserted -> putResult.entry
                is PutResult.Updated -> putResult.entry
                is PutResult.Evicted -> {
                    testOrderMap.remove(putResult.evicted.eventId)
                    pendingPersistenceTombstones.remove(putResult.evicted.eventId)
                    evictedTestIds[putResult.evicted.eventId] = seq
                    putResult.inserted
                }
            }
            testOrderMap.putIfAbsent(eventId, orderIdx)
            val finalOrderIdx = testOrderMap[eventId] ?: orderIdx
            pendingPersistenceTombstones[eventId] = PendingTombstone(
                seq = seq,
                orderIndex = finalOrderIdx,
                eventId = eventId,
                classification = IncomingFrameClassification.TEST,
                deadline = resultingEntry.deadline,
            )
            return putResult
        }
    }

    /**
     * Evaluates admission for [eventId] under [coordinatorLock] using a single [ClockSnapshot],
     * consolidating any promoted test tombstone into [TombstoneRegistry.realPool] with sticky
     * `carryUsed` preservation and staging the promotion in `pendingPersistenceTombstones`.
     */
    fun evaluateAdmissionLocked(
        eventId: String,
        frameClassification: IncomingFrameClassification,
        ownsLiveSlot: Boolean,
        onEvictReal: ((TombstoneEntry) -> Unit)? = null,
    ): TerminalDecision {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val snap = clock.snapshot()
        pruneOrderMapsLocked(snap)

        val existingReal = registry.realPool.get(eventId, snap)
        when (frameClassification) {
            IncomingFrameClassification.REAL -> {
                val removedTest = registry.testPool.remove(eventId, snap)
                val removedTestOrder = testOrderMap.remove(eventId)
                if (removedTest != null) {
                    val stickyCarry = (existingReal?.deadline?.carryUsed == true) ||
                        removedTest.deadline.carryUsed ||
                        (pendingPersistenceTombstones[eventId]?.deadline?.carryUsed == true)
                    val promotedDeadline = if (removedTest.deadline.carryUsed == stickyCarry) {
                        removedTest.deadline
                    } else {
                        removedTest.deadline.copy(carryUsed = true)
                    }
                    val orderIdx = realOrderMap[eventId] ?: removedTestOrder ?: (++nextOrderIndex)
                    evictedRealIds.remove(eventId)
                    evictedTestIds.remove(eventId)
                    val seq = ++mutationSeq
                    val putResult = registry.realPool.put(eventId, promotedDeadline, snap)
                    val resultingEntry = when (putResult) {
                        is PutResult.Inserted -> putResult.entry
                        is PutResult.Updated -> putResult.entry
                        is PutResult.Evicted -> {
                            realOrderMap.remove(putResult.evicted.eventId)
                            pendingPersistenceTombstones.remove(putResult.evicted.eventId)
                            evictedRealIds[putResult.evicted.eventId] = seq
                            putResult.inserted
                        }
                    }
                    realOrderMap.putIfAbsent(eventId, orderIdx)
                    pendingPersistenceTombstones[eventId] = PendingTombstone(
                        seq = seq,
                        orderIndex = realOrderMap[eventId] ?: orderIdx,
                        eventId = eventId,
                        classification = IncomingFrameClassification.REAL,
                        deadline = resultingEntry.deadline,
                    )
                    if (putResult is PutResult.Evicted) {
                        onEvictReal?.invoke(putResult.evicted)
                    }
                    return TerminalDecision.REJECTED_TERMINAL
                }
                if (existingReal != null) {
                    return TerminalDecision.REJECTED_TERMINAL
                }
            }
            IncomingFrameClassification.TEST -> {
                if (existingReal != null || registry.testPool.contains(eventId, snap)) {
                    return TerminalDecision.REJECTED_TERMINAL
                }
            }
        }

        val storageState = currentStorageStateLocked(snap)
        if (ownsLiveSlot) {
            if (frameClassification == IncomingFrameClassification.TEST && storageState.isDegraded) {
                return TerminalDecision.REJECTED_DEGRADED_TEST_ALERT
            }
            return TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION
        }

        return evaluateUnseenAdmissionMatrix(
            frame = frameClassification,
            realSaturated = registry.realPool.isSaturated(snap),
            testSaturated = registry.testPool.isSaturated(snap),
            storageState = storageState,
        )
    }

    /**
     * Ensures the ledger has hydrated from [DataStore], waiting up to [timeoutMs] (default `500 ms`).
     *
     * If [timeoutMs] elapses before the initial [DataStore.edit] completes, transitions immediately
     * to [LedgerStorageState.DEGRADED_IO_ERROR] without cancelling the background hydration job;
     * when the background hydration eventually completes, it union-merges disk entries with
     * in-memory tombstones without evicting newer in-memory entries.
     */
    suspend fun ensureHydrated(timeoutMs: Long = DEFAULT_HYDRATION_TIMEOUT_MS): LedgerStorageState {
        check(!Thread.holdsLock(coordinatorLock)) {
            "ensureHydrated must not be called while holding coordinatorLock"
        }
        require(timeoutMs >= 0L) { "timeoutMs must be >= 0: $timeoutMs" }

        val deferred: Deferred<LedgerStorageState>
        synchronized(coordinatorLock) {
            if (hydrationCompleted) {
                return currentStorageStateLocked()
            }
            val existing = activeHydrationDeferred
            deferred = if (existing != null && existing.isActive) {
                existing
            } else {
                persistenceScope.async {
                    syncLedgerWithDataStore()
                }.also { activeHydrationDeferred = it }
            }
        }

        val completedState = withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        if (completedState != null) {
            return completedState
        }

        return synchronized(coordinatorLock) {
            if (!hydrationCompleted) {
                hydrationTimedOut = true
            }
            currentStorageStateLocked()
        }
    }

    private class InternalReconciliationException(override val cause: RuntimeException) : RuntimeException(cause)

    private data class ReconcileResult(
        val committedSeq: Long,
        val persistedEventIds: Set<String>,
    )

    /**
     * Synchronizes in-memory tombstones, saturation horizons, and corruption deadlines with
     * [DataStore] under [persistenceMutex].
     *
     * Enforces lock order `persistenceMutex -> coordinatorLock` and acknowledges
     * `pendingPersistenceTombstones` and evicted IDs up to `committedSeq` ONLY after
     * [DataStore.edit] returns normally and confirms evicted IDs are absent from persisted entries.
     */
    suspend fun syncLedgerWithDataStore(): LedgerStorageState {
        check(!Thread.holdsLock(coordinatorLock)) {
            "syncLedgerWithDataStore must not be called while holding coordinatorLock"
        }

        return persistenceMutex.withLock {
            val committedSeq: Long
            val persistedEventIds: Set<String>
            try {
                var seq = 0L
                var persistedIds: Set<String> = emptySet()
                dataStore.edit { prefs ->
                    synchronized(coordinatorLock) {
                        try {
                            val result = reconcileDiskAndMemoryLocked(prefs)
                            seq = result.committedSeq
                            persistedIds = result.persistedEventIds
                        } catch (e: RuntimeException) {
                            throw InternalReconciliationException(e)
                        }
                    }
                }
                committedSeq = seq
                persistedEventIds = persistedIds
            } catch (e: InternalReconciliationException) {
                throw e.cause
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (e: CorruptionException) {
                logError("Ledger protobuf corruption during DataStore edit", e)
                return@withLock synchronized(coordinatorLock) {
                    val snap = clock.snapshot()
                    val freshFileCorrupt = DeadlineRecord(
                        bootCount = snap.bootCount,
                        elapsedAtWriteMs = snap.elapsedRealtimeMs,
                        elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, registry.horizonMs),
                        carryUsed = false,
                    )
                    fileCorruptDeadline = mergeDeadlineRecords(
                        preferredOnTie = freshFileCorrupt,
                        other = fileCorruptDeadline,
                        current = snap,
                        horizonMs = registry.horizonMs,
                    )
                    ioDegraded = false
                    hydrationTimedOut = false
                    currentStorageStateLocked(snap)
                }
            } catch (e: IOException) {
                logError("Ledger DataStore I/O failure", e)
                return@withLock synchronized(coordinatorLock) {
                    ioDegraded = true
                    currentStorageStateLocked()
                }
            } catch (e: SecurityException) {
                logError("Storage security exception during ledger DataStore sync", e)
                onNonFatalError?.invoke("Storage security exception during ledger DataStore sync", e)
                return@withLock synchronized(coordinatorLock) {
                    ioDegraded = true
                    currentStorageStateLocked()
                }
            } catch (e: UncheckedIOException) {
                logError("Unchecked I/O exception during ledger DataStore sync", e)
                onNonFatalError?.invoke("Unchecked I/O exception during ledger DataStore sync", e)
                return@withLock synchronized(coordinatorLock) {
                    ioDegraded = true
                    currentStorageStateLocked()
                }
            }

            synchronized(coordinatorLock) {
                acknowledgeCommittedPendingSeqLocked(committedSeq, persistedEventIds)
                ioDegraded = false
                hydrationTimedOut = false
                hydrationCompleted = true
                currentStorageStateLocked()
            }
        }
    }

    private data class ConsolidatedEntry(
        val eventId: String,
        val classification: IncomingFrameClassification,
        val deadline: DeadlineRecord,
    )

    /**
     * Executes inside `dataStore.edit` while holding both `persistenceMutex` and `coordinatorLock`.
     * Performs non-evicting disk/memory union-merge, normalizes all records to a single [ClockSnapshot],
     * updates [prefs], and returns the `mutationSeq` and persisted event-ID set to acknowledge once `edit` commits.
     */
    private fun reconcileDiskAndMemoryLocked(prefs: MutablePreferences): ReconcileResult {
        val snap = clock.snapshot()
        pruneOrderMapsLocked(snap)

        val wasResetOnCorruption = prefs[KEY_FILE_RESET_ON_CORRUPTION] == true
        val rawSet = prefs[KEY_TERMINAL_ENTRIES_SET] ?: emptySet()
        val parseResult = TerminalLedgerSerializer.decodeEntries(rawSet)

        var hadMalformedMetadata = false

        fun readMetadataDeadline(key: Preferences.Key<String>): DeadlineRecord? {
            val raw = prefs[key] ?: return null
            val decoded = TerminalLedgerSerializer.decodeDeadline(raw)
            if (decoded == null) {
                hadMalformedMetadata = true
            }
            return decoded
        }

        val diskRealSat = readMetadataDeadline(KEY_REAL_SAT_RECORD)
        val diskTestSat = readMetadataDeadline(KEY_TEST_SAT_RECORD)
        val diskPartialCorrupt = readMetadataDeadline(KEY_PARTIAL_CORRUPT_DEADLINE)
        val diskFileCorrupt = readMetadataDeadline(KEY_FILE_CORRUPT_DEADLINE)

        // 1. Collect all live in-memory entries in their current FIFO order
        val memEntries = LinkedHashMap<String, ConsolidatedEntry>()

        for ((eventId, _) in realOrderMap) {
            val entry = registry.realPool.get(eventId, snap) ?: continue
            memEntries[eventId] = ConsolidatedEntry(
                eventId = eventId,
                classification = IncomingFrameClassification.REAL,
                deadline = entry.deadline,
            )
        }
        for ((eventId, _) in testOrderMap) {
            val entry = registry.testPool.get(eventId, snap) ?: continue
            val existing = memEntries[eventId]
            if (existing != null) {
                memEntries[eventId] = mergeConsolidated(
                    preferred = existing,
                    other = ConsolidatedEntry(eventId, IncomingFrameClassification.TEST, entry.deadline),
                    snap = snap,
                )
            } else {
                memEntries[eventId] = ConsolidatedEntry(
                    eventId = eventId,
                    classification = IncomingFrameClassification.TEST,
                    deadline = entry.deadline,
                )
            }
        }
        for (pending in pendingPersistenceTombstones.values) {
            if (
                (pending.classification == IncomingFrameClassification.REAL && pending.eventId in evictedRealIds) ||
                (pending.classification == IncomingFrameClassification.TEST && (pending.eventId in evictedTestIds || pending.eventId in evictedRealIds))
            ) {
                continue
            }
            val normPending = normalizeRecord(pending.deadline, snap, registry.horizonMs) ?: continue
            val candidate = ConsolidatedEntry(pending.eventId, pending.classification, normPending)
            val existing = memEntries[pending.eventId]
            memEntries[pending.eventId] = if (existing != null) {
                mergeConsolidated(preferred = existing, other = candidate, snap = snap)
            } else {
                candidate
            }
        }

        // 2. Process disk entries (sorted by ascending disk orderIndex), merging collisions with memEntries
        val diskOnlyEntries = LinkedHashMap<String, ConsolidatedEntry>()
        for (diskRec in parseResult.entries) {
            val normDiskDeadline = normalizeRecord(diskRec.deadline, snap, registry.horizonMs) ?: continue
            val diskCandidate = ConsolidatedEntry(
                eventId = diskRec.eventId,
                classification = diskRec.classification,
                deadline = normDiskDeadline,
            )
            val inMem = memEntries[diskRec.eventId]
            if (inMem != null) {
                // Disk wins ties per D2 whole-record merge, with sticky carryUsed and REAL dominance
                memEntries[diskRec.eventId] = mergeConsolidated(
                    preferred = diskCandidate,
                    other = inMem,
                    snap = snap,
                )
            } else if (
                (diskRec.classification == IncomingFrameClassification.REAL && diskRec.eventId in evictedRealIds) ||
                (diskRec.classification == IncomingFrameClassification.TEST && (diskRec.eventId in evictedTestIds || diskRec.eventId in evictedRealIds))
            ) {
                // Already evicted in this process; fold into saturation horizon rather than resurrecting into pool
                if (diskRec.classification == IncomingFrameClassification.REAL) {
                    registry.realPool.extendSaturation(normDiskDeadline, snap)
                } else {
                    registry.testPool.extendSaturation(normDiskDeadline, snap)
                }
            } else {
                val prevDisk = diskOnlyEntries[diskRec.eventId]
                diskOnlyEntries[diskRec.eventId] = if (prevDisk != null) {
                    mergeConsolidated(preferred = prevDisk, other = diskCandidate, snap = snap)
                } else {
                    diskCandidate
                }
            }
        }

        // 3. Rebuild REAL and TEST pools without evicting any pending/live in-memory tombstones
        rebuildPoolWithUnionMergeLocked(
            pool = registry.realPool,
            orderMap = realOrderMap,
            diskOnlyForPool = diskOnlyEntries.values.filter { it.classification == IncomingFrameClassification.REAL },
            memForPool = memEntries.values.filter { it.classification == IncomingFrameClassification.REAL },
            snap = snap,
        )
        rebuildPoolWithUnionMergeLocked(
            pool = registry.testPool,
            orderMap = testOrderMap,
            diskOnlyForPool = diskOnlyEntries.values.filter { it.classification == IncomingFrameClassification.TEST },
            memForPool = memEntries.values.filter { it.classification == IncomingFrameClassification.TEST },
            snap = snap,
        )

        // 4. Merge and persist saturation horizons
        if (diskRealSat != null) {
            registry.realPool.extendSaturation(diskRealSat, snap)
        }
        if (diskTestSat != null) {
            registry.testPool.extendSaturation(diskTestSat, snap)
        }
        val finalRealSat = registry.realPool.satRecord
        if (finalRealSat != null) {
            prefs[KEY_REAL_SAT_RECORD] = TerminalLedgerSerializer.encodeDeadline(finalRealSat)
        } else {
            prefs.remove(KEY_REAL_SAT_RECORD)
        }
        val finalTestSat = registry.testPool.satRecord
        if (finalTestSat != null) {
            prefs[KEY_TEST_SAT_RECORD] = TerminalLedgerSerializer.encodeDeadline(finalTestSat)
        } else {
            prefs.remove(KEY_TEST_SAT_RECORD)
        }

        // 5. Merge and persist corruption horizons
        fileCorruptDeadline = mergeDeadlineRecords(
            preferredOnTie = diskFileCorrupt,
            other = fileCorruptDeadline,
            current = snap,
            horizonMs = registry.horizonMs,
        )
        if (wasResetOnCorruption) {
            val freshFileCorrupt = DeadlineRecord(
                bootCount = snap.bootCount,
                elapsedAtWriteMs = snap.elapsedRealtimeMs,
                elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, registry.horizonMs),
                carryUsed = false,
            )
            fileCorruptDeadline = mergeDeadlineRecords(
                preferredOnTie = freshFileCorrupt,
                other = fileCorruptDeadline,
                current = snap,
                horizonMs = registry.horizonMs,
            )
            prefs.remove(KEY_FILE_RESET_ON_CORRUPTION)
        }
        val resolvedFileCorrupt = fileCorruptDeadline
        if (resolvedFileCorrupt != null) {
            prefs[KEY_FILE_CORRUPT_DEADLINE] = TerminalLedgerSerializer.encodeDeadline(resolvedFileCorrupt)
        } else {
            prefs.remove(KEY_FILE_CORRUPT_DEADLINE)
        }

        partialCorruptDeadline = mergeDeadlineRecords(
            preferredOnTie = diskPartialCorrupt,
            other = partialCorruptDeadline,
            current = snap,
            horizonMs = registry.horizonMs,
        )
        if (parseResult.hadMalformedEntries || hadMalformedMetadata) {
            val freshPartialCorrupt = DeadlineRecord(
                bootCount = snap.bootCount,
                elapsedAtWriteMs = snap.elapsedRealtimeMs,
                elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, registry.horizonMs),
                carryUsed = false,
            )
            partialCorruptDeadline = mergeDeadlineRecords(
                preferredOnTie = freshPartialCorrupt,
                other = partialCorruptDeadline,
                current = snap,
                horizonMs = registry.horizonMs,
            )
        }
        val resolvedPartialCorrupt = partialCorruptDeadline
        if (resolvedPartialCorrupt != null) {
            prefs[KEY_PARTIAL_CORRUPT_DEADLINE] = TerminalLedgerSerializer.encodeDeadline(resolvedPartialCorrupt)
        } else {
            prefs.remove(KEY_PARTIAL_CORRUPT_DEADLINE)
        }

        // 6. Encode all live entries to KEY_TERMINAL_ENTRIES_SET
        val encodedEntries = LinkedHashSet<String>(realOrderMap.size + testOrderMap.size)
        val persistedIds = HashSet<String>(realOrderMap.size + testOrderMap.size)
        for ((eventId, orderIdx) in realOrderMap) {
            val entry = registry.realPool.get(eventId, snap) ?: continue
            persistedIds.add(eventId)
            encodedEntries.add(
                TerminalLedgerSerializer.encodeEntry(
                    PersistedTombstoneRecord(
                        orderIndex = orderIdx,
                        eventId = eventId,
                        classification = IncomingFrameClassification.REAL,
                        deadline = entry.deadline,
                    )
                )
            )
        }
        for ((eventId, orderIdx) in testOrderMap) {
            val entry = registry.testPool.get(eventId, snap) ?: continue
            persistedIds.add(eventId)
            encodedEntries.add(
                TerminalLedgerSerializer.encodeEntry(
                    PersistedTombstoneRecord(
                        orderIndex = orderIdx,
                        eventId = eventId,
                        classification = IncomingFrameClassification.TEST,
                        deadline = entry.deadline,
                    )
                )
            )
        }
        prefs[KEY_TERMINAL_ENTRIES_SET] = encodedEntries

        return ReconcileResult(
            committedSeq = mutationSeq,
            persistedEventIds = persistedIds,
        )
    }

    private fun mergeConsolidated(
        preferred: ConsolidatedEntry,
        other: ConsolidatedEntry,
        snap: ClockSnapshot,
    ): ConsolidatedEntry {
        val effClass = if (
            preferred.classification == IncomingFrameClassification.REAL ||
            other.classification == IncomingFrameClassification.REAL
        ) {
            IncomingFrameClassification.REAL
        } else {
            IncomingFrameClassification.TEST
        }
        val stickyCarry = preferred.deadline.carryUsed || other.deadline.carryUsed
        val mergedDeadline = (mergeDeadlineRecords(
            preferredOnTie = preferred.deadline,
            other = other.deadline,
            current = snap,
            horizonMs = registry.horizonMs,
        ) ?: preferred.deadline).let { d ->
            if (d.carryUsed == stickyCarry) d else d.copy(carryUsed = true)
        }
        return ConsolidatedEntry(
            eventId = preferred.eventId,
            classification = effClass,
            deadline = mergedDeadline,
        )
    }

    private fun rebuildPoolWithUnionMergeLocked(
        pool: TombstonePool,
        orderMap: LinkedHashMap<String, Long>,
        diskOnlyForPool: List<ConsolidatedEntry>,
        memForPool: List<ConsolidatedEntry>,
        snap: ClockSnapshot,
    ) {
        // Clear current live entries from pool so we can insert diskSurvivors ahead of memForPool
        val currentIds = orderMap.keys.toList()
        for (id in currentIds) {
            pool.remove(id, snap)
        }
        orderMap.clear()

        val availableForDiskOnly = (pool.capacity - memForPool.size).coerceAtLeast(0)
        if (diskOnlyForPool.size > availableForDiskOnly) {
            val overflowCount = diskOnlyForPool.size - availableForDiskOnly
            for (i in 0 until overflowCount) {
                pool.extendSaturation(diskOnlyForPool[i].deadline, snap)
            }
        }
        val survivingDiskOnly = if (availableForDiskOnly > 0) {
            diskOnlyForPool.takeLast(availableForDiskOnly)
        } else {
            emptyList()
        }

        // If memForPool exceeds capacity (should not happen since memForPool came from pool),
        // fold any excess oldest entries into saturation
        val survivingMem = if (memForPool.size > pool.capacity) {
            val overflowCount = memForPool.size - pool.capacity
            for (i in 0 until overflowCount) {
                pool.extendSaturation(memForPool[i].deadline, snap)
            }
            memForPool.takeLast(pool.capacity)
        } else {
            memForPool
        }

        for (entry in survivingDiskOnly) {
            pool.put(entry.eventId, entry.deadline, snap)
            orderMap[entry.eventId] = ++nextOrderIndex
        }
        for (entry in survivingMem) {
            pool.put(entry.eventId, entry.deadline, snap)
            orderMap[entry.eventId] = ++nextOrderIndex
        }
    }

    private fun acknowledgeCommittedPendingSeqLocked(
        committedSeq: Long,
        persistedEventIds: Set<String>,
    ) {
        val iter = pendingPersistenceTombstones.iterator()
        while (iter.hasNext()) {
            val item = iter.next().value
            if (item.seq <= committedSeq) {
                iter.remove()
            }
        }

        val evictedRealIter = evictedRealIds.iterator()
        while (evictedRealIter.hasNext()) {
            val (eventId, evictedSeq) = evictedRealIter.next()
            if (evictedSeq <= committedSeq && eventId !in persistedEventIds) {
                evictedRealIter.remove()
            }
        }

        val evictedTestIter = evictedTestIds.iterator()
        while (evictedTestIter.hasNext()) {
            val (eventId, evictedSeq) = evictedTestIter.next()
            if (evictedSeq <= committedSeq && eventId !in persistedEventIds) {
                evictedTestIter.remove()
            }
        }
    }

    private fun pruneOrderMapsLocked(snap: ClockSnapshot) {
        registry.realPool.pruneExpired(snap)
        registry.testPool.pruneExpired(snap)

        val realIter = realOrderMap.iterator()
        while (realIter.hasNext()) {
            val id = realIter.next().key
            if (registry.realPool.get(id, snap) == null) {
                realIter.remove()
            }
        }

        val testIter = testOrderMap.iterator()
        while (testIter.hasNext()) {
            val id = testIter.next().key
            if (registry.testPool.get(id, snap) == null) {
                testIter.remove()
            }
        }

        val pendingIter = pendingPersistenceTombstones.iterator()
        while (pendingIter.hasNext()) {
            val item = pendingIter.next().value
            if (normalizeRecord(item.deadline, snap, registry.horizonMs) == null) {
                pendingIter.remove()
            }
        }
    }

    private fun logError(message: String, throwable: Throwable) {
        try {
            Log.e(TAG, message, throwable)
        } catch (_: RuntimeException) {
            // Unmocked android.util.Log in pure JVM unit tests.
        }
    }

    companion object {
        const val DEFAULT_HYDRATION_TIMEOUT_MS: Long = 500L
        private const val TAG = "TerminalLedgerStorage"
    }
}
