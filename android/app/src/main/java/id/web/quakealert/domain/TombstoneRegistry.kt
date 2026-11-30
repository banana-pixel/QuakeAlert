// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

enum class IncomingFrameClassification { REAL, TEST }

enum class LedgerStorageState {
    READY,
    DEGRADED_PARTIAL_CORRUPTION,
    DEGRADED_FILE_CORRUPTION,
    DEGRADED_IO_ERROR,
    ;

    val isDegraded: Boolean get() = this != READY
}

enum class TerminalDecision {
    PROCEED_NOT_TERMINAL,
    PROCEED_LIVE_SLOT_ESCALATION,
    REJECTED_TERMINAL,
    REJECTED_REAL_TOMBSTONE_CAPACITY_EXHAUSTED,
    REJECTED_TEST_TOMBSTONE_CAPACITY_EXHAUSTED,
    REJECTED_DEGRADED_TEST_ALERT,
}

sealed interface PromotionResult {
    data object NotFoundOrExpired : PromotionResult

    data class Promoted(
        val putResult: PutResult,
    ) : PromotionResult
}

/**
 * Pure Kotlin evaluation of unseen incoming earthquake alert frames against pool saturation
 * and storage degradation states.
 *
 * Rules:
 * - REAL: if realSaturated -> REJECTED_REAL_TOMBSTONE_CAPACITY_EXHAUSTED (L2 beats L4);
 *         else -> PROCEED_NOT_TERMINAL (READY or degraded life-safety fail-open).
 * - TEST: if testSaturated -> REJECTED_TEST_TOMBSTONE_CAPACITY_EXHAUSTED (L3);
 *         else if storageState.isDegraded -> REJECTED_DEGRADED_TEST_ALERT (D4);
 *         else -> PROCEED_NOT_TERMINAL.
 */
fun evaluateUnseenAdmissionMatrix(
    frame: IncomingFrameClassification,
    realSaturated: Boolean,
    testSaturated: Boolean,
    storageState: LedgerStorageState,
): TerminalDecision = when (frame) {
    IncomingFrameClassification.REAL -> {
        when {
            realSaturated -> TerminalDecision.REJECTED_REAL_TOMBSTONE_CAPACITY_EXHAUSTED
            else -> TerminalDecision.PROCEED_NOT_TERMINAL
        }
    }

    IncomingFrameClassification.TEST -> {
        when {
            testSaturated -> TerminalDecision.REJECTED_TEST_TOMBSTONE_CAPACITY_EXHAUSTED
            storageState.isDegraded -> TerminalDecision.REJECTED_DEGRADED_TEST_ALERT
            else -> TerminalDecision.PROCEED_NOT_TERMINAL
        }
    }
}

/**
 * Domain registry managing separate real and test tombstone pools, pre-emptive promotion,
 * and lifecycle admission decisions.
 *
 * Thread-safety contract (CKPT-T04-058 R1):
 * This class and its underlying [realPool] and [testPool] are NOT thread-safe. All operations —
 * including read queries ([isTerminal], [evaluateAdmission]) that prune expired entries — mutate
 * internal pool state and require external synchronization under `coordinatorLock`.
 */
class TombstoneRegistry(
    private val clock: ClockSource,
    val horizonMs: Long = TERMINAL_HORIZON_MS,
    val realPool: TombstonePool = TombstonePool(MAX_REAL_TOMBSTONES, clock, horizonMs),
    val testPool: TombstonePool = TombstonePool(MAX_TEST_TOMBSTONES, clock, horizonMs),
) {
    init {
        require(horizonMs > 0L) { "horizonMs must be > 0: $horizonMs" }
        require(realPool.horizonMs == horizonMs) {
            "realPool.horizonMs (${realPool.horizonMs}) must match registry horizonMs ($horizonMs)"
        }
        require(testPool.horizonMs == horizonMs) {
            "testPool.horizonMs (${testPool.horizonMs}) must match registry horizonMs ($horizonMs)"
        }
    }

    fun isTerminal(eventId: String): Boolean {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val snap = clock.snapshot()
        return realPool.contains(eventId, snap) || testPool.contains(eventId, snap)
    }

    internal fun recordTerminal(
        eventId: String,
        classification: IncomingFrameClassification,
    ): PutResult {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val snap = clock.snapshot()
        val targetPool =
            when (classification) {
                IncomingFrameClassification.REAL -> realPool
                IncomingFrameClassification.TEST -> testPool
            }
        val existingCarryUsed = targetPool.get(eventId, snap)?.deadline?.carryUsed == true
        val deadline =
            DeadlineRecord(
                bootCount = snap.bootCount,
                elapsedAtWriteMs = snap.elapsedRealtimeMs,
                elapsedDeadlineMs = saturatingAdd(snap.elapsedRealtimeMs, horizonMs),
                carryUsed = existingCarryUsed,
            )
        return targetPool.put(eventId, deadline, snap)
    }

    /**
     * When promoting a test tombstone into a full real pool:
     * 1. Remove the event from the test pool.
     * 2. Insert it into the real pool.
     * 3. Allow the real pool's normal `put()` path to perform FIFO eviction and saturation-horizon extension.
     * 4. Return/report the resulting eviction through the defined result type.
     * Do not introduce a separate promotion-specific eviction implementation.
     */
    fun promoteTestToReal(
        eventId: String,
        snap: ClockSnapshot = clock.snapshot(),
    ): PromotionResult {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val removedTest = testPool.remove(eventId, snap) ?: return PromotionResult.NotFoundOrExpired
        val putResult = realPool.put(removedTest.eventId, removedTest.deadline, snap)
        return PromotionResult.Promoted(putResult)
    }

    fun evaluateAdmission(
        eventId: String,
        frameClassification: IncomingFrameClassification,
        ownsLiveSlot: Boolean,
        storageState: LedgerStorageState,
        onEvictReal: ((TombstoneEntry) -> Unit)? = null,
    ): TerminalDecision {
        require(eventId.isNotBlank()) { "eventId must be non-blank" }
        val snap = clock.snapshot()
        if (realPool.contains(eventId, snap)) return TerminalDecision.REJECTED_TERMINAL
        when (frameClassification) {
            IncomingFrameClassification.REAL -> {
                when (val promo = promoteTestToReal(eventId, snap)) {
                    is PromotionResult.Promoted -> {
                        if (promo.putResult is PutResult.Evicted) {
                            onEvictReal?.invoke(promo.putResult.evicted)
                        }
                        return TerminalDecision.REJECTED_TERMINAL
                    }

                    PromotionResult.NotFoundOrExpired -> {
                        Unit
                    }
                }
            }

            IncomingFrameClassification.TEST -> {
                if (testPool.contains(eventId, snap)) return TerminalDecision.REJECTED_TERMINAL
            }
        }
        if (ownsLiveSlot) {
            if (frameClassification == IncomingFrameClassification.TEST && storageState.isDegraded) {
                return TerminalDecision.REJECTED_DEGRADED_TEST_ALERT
            }
            return TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION
        }

        return evaluateUnseenAdmissionMatrix(
            frame = frameClassification,
            realSaturated = realPool.isSaturated(snap),
            testSaturated = testPool.isSaturated(snap),
            storageState = storageState,
        )
    }
}
