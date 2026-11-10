// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TombstonePoolTest {

    private val clock = FakeClock(elapsedRealtimeMs = 0L, bootCount = 1)

    @Test
    fun `deadline validation rejects invalid parameters`() {
        try {
            DeadlineRecord(bootCount = -2, elapsedAtWriteMs = 0L, elapsedDeadlineMs = 100L, carryUsed = false)
            fail("Expected IllegalArgumentException for bootCount < -1")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("bootCount"))
        }

        try {
            DeadlineRecord(bootCount = 1, elapsedAtWriteMs = -1L, elapsedDeadlineMs = 100L, carryUsed = false)
            fail("Expected IllegalArgumentException for elapsedAtWriteMs < 0")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("elapsedAtWriteMs"))
        }

        try {
            DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 200L, elapsedDeadlineMs = 100L, carryUsed = false)
            fail("Expected IllegalArgumentException for elapsedDeadlineMs < elapsedAtWriteMs")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("elapsedDeadlineMs"))
        }
    }

    @Test
    fun `saturatingAdd prevents Long overflow`() {
        assertEquals(105L, saturatingAdd(100L, 5L))
        assertEquals(Long.MAX_VALUE, saturatingAdd(Long.MAX_VALUE - 10L, 20L))
        assertEquals(Long.MAX_VALUE, saturatingAdd(Long.MAX_VALUE - 5L, 5L))
    }

    @Test
    fun `same-boot normalization retains record until expired`() {
        clock.set(elapsedMs = 100_000L, boots = 1)
        val record = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 10_000L, elapsedDeadlineMs = 970_000L, carryUsed = false)

        val active = normalizeRecord(record, clock.snapshot())
        assertNotNull(active)
        assertEquals(record, active)

        // Advance to exactly deadline
        clock.set(elapsedMs = 970_000L, boots = 1)
        val expired = normalizeRecord(record, clock.snapshot())
        assertNull(expired)
    }

    @Test
    fun `reboot normalization grants single carry and expires on second reboot`() {
        val record = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 10_000L, elapsedDeadlineMs = 970_000L, carryUsed = false)

        // First reboot: bootCount 1 -> 2
        clock.set(elapsedMs = 5_000L, boots = 2)
        val carried = normalizeRecord(record, clock.snapshot(), horizonMs = 960_000L)
        assertNotNull(carried)
        assertEquals(2, carried!!.bootCount)
        assertEquals(5_000L, carried.elapsedAtWriteMs)
        assertEquals(965_000L, carried.elapsedDeadlineMs)
        assertTrue(carried.carryUsed)

        // Second reboot: bootCount 2 -> 3
        clock.set(elapsedMs = 2_000L, boots = 3)
        val secondReboot = normalizeRecord(carried, clock.snapshot(), horizonMs = 960_000L)
        assertNull(secondReboot)
    }

    @Test
    fun `bootCount minus one handles regression and non-regression`() {
        val record = DeadlineRecord(bootCount = -1, elapsedAtWriteMs = 50_000L, elapsedDeadlineMs = 1_010_000L, carryUsed = false)

        // Regression: elapsedRealtime 5_000 < write 50_000 proves reboot
        clock.set(elapsedMs = 5_000L, boots = -1)
        val regressed = normalizeRecord(record, clock.snapshot(), horizonMs = 960_000L)
        assertNotNull(regressed)
        assertEquals(-1, regressed!!.bootCount)
        assertEquals(5_000L, regressed.elapsedAtWriteMs)
        assertEquals(965_000L, regressed.elapsedDeadlineMs)
        assertTrue(regressed.carryUsed)

        // Second regression with carryUsed = true -> expires
        clock.set(elapsedMs = 1_000L, boots = -1)
        assertNull(normalizeRecord(regressed, clock.snapshot(), horizonMs = 960_000L))

        // Non-regression: elapsedRealtime 60_000 in 50_000..1_010_000
        clock.set(elapsedMs = 60_000L, boots = -1)
        val noRegression = normalizeRecord(record, clock.snapshot(), horizonMs = 960_000L)
        assertNotNull(noRegression)
        assertEquals(1_010_000L, noRegression!!.elapsedDeadlineMs)
        assertFalse(noRegression.carryUsed)
    }

    @Test
    fun `whole-record merge preserves winning record and respects tie-breaking`() {
        clock.set(elapsedMs = 10_000L, boots = 1)
        val r1 = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 1_000L, elapsedDeadlineMs = 961_000L, carryUsed = false)
        val r2 = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 5_000L, elapsedDeadlineMs = 965_000L, carryUsed = false)

        // r2 has higher deadline -> r2 wins whole
        val merged1 = mergeDeadlineRecords(preferredOnTie = r1, other = r2, current = clock.snapshot())
        assertEquals(r2, merged1)

        val merged2 = mergeDeadlineRecords(preferredOnTie = r2, other = r1, current = clock.snapshot())
        assertEquals(r2, merged2)

        // Equal deadline, different carryUsed: carryUsed == true wins
        val uncarried = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 1_000L, elapsedDeadlineMs = 965_000L, carryUsed = false)
        val carried = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 2_000L, elapsedDeadlineMs = 965_000L, carryUsed = true)
        val mergedTieCarry = mergeDeadlineRecords(preferredOnTie = uncarried, other = carried, current = clock.snapshot())
        assertEquals(carried, mergedTieCarry)

        // Equal deadline, equal carryUsed: preferredOnTie wins
        val pref = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 1_000L, elapsedDeadlineMs = 965_000L, carryUsed = false)
        val other = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 3_000L, elapsedDeadlineMs = 965_000L, carryUsed = false)
        val mergedTiePref = mergeDeadlineRecords(preferredOnTie = pref, other = other, current = clock.snapshot())
        assertEquals(pref, mergedTiePref)
    }

    @Test
    fun `FIFO insertion, expiration pruning, duplicate update, and capacity eviction`() {
        val pool = TombstonePool(capacity = 3, clock = clock, horizonMs = 960_000L)
        clock.set(elapsedMs = 1_000L, boots = 1)

        // 1. Insert 3 entries
        val p1 = pool.put("E1", DeadlineRecord(1, 1_000L, 961_000L, false))
        val p2 = pool.put("E2", DeadlineRecord(1, 1_000L, 961_000L, false))
        val p3 = pool.put("E3", DeadlineRecord(1, 1_000L, 961_000L, false))

        assertTrue(p1 is PutResult.Inserted)
        assertTrue(p2 is PutResult.Inserted)
        assertTrue(p3 is PutResult.Inserted)
        assertEquals(3, pool.size())

        // 2. Duplicate update: must not shorten deadline, must preserve FIFO position
        val p2UpdateShorter = pool.put("E2", DeadlineRecord(1, 1_000L, 500_000L, false))
        assertTrue(p2UpdateShorter is PutResult.Updated)
        assertEquals(961_000L, pool.get("E2")!!.deadline.elapsedDeadlineMs)

        val p2UpdateLonger = pool.put("E2", DeadlineRecord(1, 2_000L, 970_000L, false))
        assertTrue(p2UpdateLonger is PutResult.Updated)
        assertEquals(970_000L, pool.get("E2")!!.deadline.elapsedDeadlineMs)

        // 3. 4th insertion evicts oldest (E1 was inserted first)
        val p4 = pool.put("E4", DeadlineRecord(1, 3_000L, 963_000L, false))
        assertTrue(p4 is PutResult.Evicted)
        val evicted = (p4 as PutResult.Evicted).evicted
        assertEquals("E1", evicted.eventId)
        assertEquals(3, pool.size())
        assertFalse(pool.contains("E1"))
        assertTrue(pool.contains("E2"))
        assertTrue(pool.contains("E3"))
        assertTrue(pool.contains("E4"))
        assertTrue(pool.isSaturated())
        assertEquals(961_000L, pool.saturationDeadlineMs())

        // 4. Expiration pruning avoids spurious eviction
        clock.set(elapsedMs = 964_000L, boots = 1) // E3 (deadline 963_000) and E1 expired, E4 (963_000) expired, E2 (970_000) active
        assertEquals(1, pool.size()) // Only E2 remains
        assertTrue(pool.contains("E2"))
        assertFalse(pool.contains("E3"))
        assertFalse(pool.contains("E4"))

        val p5 = pool.put("E5", DeadlineRecord(1, 964_000L, 1_924_000L, false))
        assertTrue(p5 is PutResult.Inserted) // Inserted without evicting E2
        assertEquals(2, pool.size())

        // 5. Verify duplicate update on E2 preserved its FIFO position ahead of E5
        val p6 = pool.put("E6", DeadlineRecord(1, 964_000L, 1_924_000L, false))
        assertTrue(p6 is PutResult.Inserted)
        val p7 = pool.put("E7", DeadlineRecord(1, 964_000L, 1_924_000L, false))
        assertTrue(p7 is PutResult.Evicted)
        assertEquals("E2", (p7 as PutResult.Evicted).evicted.eventId)
    }

    @Test
    fun `same-boot monotonic saturation horizon extension`() {
        val pool = TombstonePool(capacity = 2, clock = clock, horizonMs = 960_000L)
        clock.set(elapsedMs = 1_000L, boots = 1)
        pool.put("E1", DeadlineRecord(1, 1_000L, 961_000L, false))

        clock.set(elapsedMs = 50_000L, boots = 1)
        pool.put("E2", DeadlineRecord(1, 50_000L, 1_010_000L, false))

        // 3rd insert evicts E1
        clock.set(elapsedMs = 60_000L, boots = 1)
        pool.put("E3", DeadlineRecord(1, 60_000L, 1_020_000L, false))
        assertTrue(pool.isSaturated())
        assertEquals(961_000L, pool.saturationDeadlineMs())

        // 4th insert evicts E2 (deadline 1_010_000 > 961_000)
        clock.set(elapsedMs = 70_000L, boots = 1)
        pool.put("E4", DeadlineRecord(1, 70_000L, 1_030_000L, false))
        assertTrue(pool.isSaturated())
        assertEquals(1_010_000L, pool.saturationDeadlineMs())

        // Past saturation horizon: clears automatically
        clock.set(elapsedMs = 1_010_000L, boots = 1)
        assertFalse(pool.isSaturated())
        assertNull(pool.saturationDeadlineMs())
    }

    @Test
    fun `exact event-ID preservation rejects blank and does not trim alias`() {
        val registry = TombstoneRegistry(clock)
        clock.set(elapsedMs = 1_000L, boots = 1)

        // Blank validation
        val blankIds = listOf("", " ", "   ", "\t", "\n")
        for (blank in blankIds) {
            try {
                registry.isTerminal(blank)
                fail("Expected IllegalArgumentException for blank ID in isTerminal")
            } catch (_: IllegalArgumentException) {}

            try {
                registry.recordTerminal(blank, IncomingFrameClassification.REAL)
                fail("Expected IllegalArgumentException for blank ID in recordTerminal")
            } catch (_: IllegalArgumentException) {}

            try {
                registry.promoteTestToReal(blank)
                fail("Expected IllegalArgumentException for blank ID in promoteTestToReal")
            } catch (_: IllegalArgumentException) {}

            try {
                registry.evaluateAdmission(blank, IncomingFrameClassification.REAL, false, LedgerStorageState.READY)
                fail("Expected IllegalArgumentException for blank ID in evaluateAdmission")
            } catch (_: IllegalArgumentException) {}
        }

        // Exact ID without trimming: "EVENT-1" and " EVENT-1 " are separate
        registry.recordTerminal("EVENT-1", IncomingFrameClassification.REAL)
        assertTrue(registry.isTerminal("EVENT-1"))
        assertFalse(registry.isTerminal(" EVENT-1 "))
        assertEquals(
            TerminalDecision.PROCEED_NOT_TERMINAL,
            registry.evaluateAdmission(" EVENT-1 ", IncomingFrameClassification.REAL, false, LedgerStorageState.READY)
        )

        // Test pool exact lookup
        registry.recordTerminal(" TEST-1 ", IncomingFrameClassification.TEST)
        assertTrue(registry.isTerminal(" TEST-1 "))
        assertFalse(registry.isTerminal("TEST-1"))

        val promoFail = registry.promoteTestToReal("TEST-1")
        assertEquals(PromotionResult.NotFoundOrExpired, promoFail)

        val promoOk = registry.promoteTestToReal(" TEST-1 ")
        assertTrue(promoOk is PromotionResult.Promoted)
        assertTrue(registry.realPool.contains(" TEST-1 "))
        assertFalse(registry.testPool.contains(" TEST-1 "))
    }

    @Test
    fun `real and test pool independence`() {
        val registry = TombstoneRegistry(clock)
        clock.set(elapsedMs = 1_000L, boots = 1)

        // Saturate test pool (capacity 256)
        for (i in 1..256) {
            registry.recordTerminal("T$i", IncomingFrameClassification.TEST)
        }
        assertEquals(256, registry.testPool.size())
        assertFalse(registry.testPool.isSaturated())

        // 257th evicts T1 and saturates test pool
        registry.recordTerminal("T257", IncomingFrameClassification.TEST)
        assertTrue(registry.testPool.isSaturated())
        assertFalse(registry.realPool.isSaturated())
        assertEquals(0, registry.realPool.size())

        // Real admissions are completely unaffected by test saturation
        val realDecision = registry.evaluateAdmission("R_NEW", IncomingFrameClassification.REAL, false, LedgerStorageState.READY)
        assertEquals(TerminalDecision.PROCEED_NOT_TERMINAL, realDecision)

        // Unseen test alert is rejected by test saturation
        val testDecision = registry.evaluateAdmission("T_NEW", IncomingFrameClassification.TEST, false, LedgerStorageState.READY)
        assertEquals(TerminalDecision.REJECTED_TEST_TOMBSTONE_CAPACITY_EXHAUSTED, testDecision)
    }

    @Test
    fun `test-to-real promotion through normal real put path when real pool is full`() {
        val clockSource = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)
        val registry = TombstoneRegistry(
            clock = clockSource,
            realPool = TombstonePool(capacity = 2, clock = clockSource, horizonMs = 960_000L),
            testPool = TombstonePool(capacity = 2, clock = clockSource, horizonMs = 960_000L),
            horizonMs = 960_000L
        )

        // Fill real pool with R1 and R2
        clockSource.set(elapsedMs = 1_000L, boots = 1)
        registry.recordTerminal("R1", IncomingFrameClassification.REAL)
        clockSource.set(elapsedMs = 2_000L, boots = 1)
        registry.recordTerminal("R2", IncomingFrameClassification.REAL)
        assertEquals(2, registry.realPool.size())
        assertFalse(registry.realPool.isSaturated())

        // Add test tombstone for E_promo
        clockSource.set(elapsedMs = 3_000L, boots = 1)
        registry.recordTerminal("E_promo", IncomingFrameClassification.TEST)
        assertTrue(registry.testPool.contains("E_promo"))

        // Promote when real alert arrives: real pool normal put path evicts R1 and extends saturation
        var evictedReported: TombstoneEntry? = null
        val decision = registry.evaluateAdmission(
            eventId = "E_promo",
            frameClassification = IncomingFrameClassification.REAL,
            ownsLiveSlot = false,
            storageState = LedgerStorageState.READY,
            onEvictReal = { evictedReported = it }
        )

        assertEquals(TerminalDecision.REJECTED_TERMINAL, decision)
        assertFalse(registry.testPool.contains("E_promo"))
        assertTrue(registry.realPool.contains("E_promo"))
        assertFalse(registry.realPool.contains("R1"))
        assertTrue(registry.realPool.contains("R2"))
        assertEquals(2, registry.realPool.size())
        assertTrue(registry.realPool.isSaturated())
        assertEquals(961_000L, registry.realPool.saturationDeadlineMs())
        assertNotNull(evictedReported)
        assertEquals("R1", evictedReported!!.eventId)
    }

    @Test
    fun `eviction callback exception leaves pool in consistent state`() {
        val clockSource = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)
        val registry = TombstoneRegistry(
            clock = clockSource,
            realPool = TombstonePool(capacity = 2, clock = clockSource, horizonMs = 960_000L),
            testPool = TombstonePool(capacity = 2, clock = clockSource, horizonMs = 960_000L),
            horizonMs = 960_000L
        )

        clockSource.set(elapsedMs = 1_000L, boots = 1)
        registry.recordTerminal("R1", IncomingFrameClassification.REAL)
        registry.recordTerminal("R2", IncomingFrameClassification.REAL)
        registry.recordTerminal("E_promo", IncomingFrameClassification.TEST)

        try {
            registry.evaluateAdmission(
                eventId = "E_promo",
                frameClassification = IncomingFrameClassification.REAL,
                ownsLiveSlot = false,
                storageState = LedgerStorageState.READY,
                onEvictReal = { throw RuntimeException("eviction listener failure") }
            )
            fail("Expected RuntimeException from eviction callback")
        } catch (_: RuntimeException) {}

        // Assert post-mutation consistency
        assertFalse(registry.testPool.contains("E_promo"))
        assertTrue(registry.realPool.contains("E_promo"))
        assertFalse(registry.realPool.contains("R1"))
        assertEquals(2, registry.realPool.size())
        assertTrue(registry.realPool.isSaturated())
    }

    @Test
    fun `admission matrix exhaustively covers 32 combinations and live slot escalation`() {
        val frames = listOf(IncomingFrameClassification.REAL, IncomingFrameClassification.TEST)
        val realSatStates = listOf(false, true)
        val testSatStates = listOf(false, true)
        val storageStates = listOf(
            LedgerStorageState.READY,
            LedgerStorageState.DEGRADED_PARTIAL_CORRUPTION,
            LedgerStorageState.DEGRADED_FILE_CORRUPTION,
            LedgerStorageState.DEGRADED_IO_ERROR
        )

        var count = 0
        for (frame in frames) {
            for (realSat in realSatStates) {
                for (testSat in testSatStates) {
                    for (storage in storageStates) {
                        val decision = evaluateUnseenAdmissionMatrix(
                            frame = frame,
                            realSaturated = realSat,
                            testSaturated = testSat,
                            storageState = storage
                        )
                        count++
                        when (frame) {
                            IncomingFrameClassification.REAL -> {
                                if (realSat) {
                                    // L2 precedence over L4: saturation rejects REAL even under degraded storage
                                    assertEquals(TerminalDecision.REJECTED_REAL_TOMBSTONE_CAPACITY_EXHAUSTED, decision)
                                } else {
                                    // READY or degraded fail-open for life safety (L4)
                                    assertEquals(TerminalDecision.PROCEED_NOT_TERMINAL, decision)
                                }
                            }
                            IncomingFrameClassification.TEST -> {
                                if (testSat) {
                                    assertEquals(TerminalDecision.REJECTED_TEST_TOMBSTONE_CAPACITY_EXHAUSTED, decision)
                                } else if (storage.isDegraded) {
                                    assertEquals(TerminalDecision.REJECTED_DEGRADED_TEST_ALERT, decision)
                                } else {
                                    assertEquals(TerminalDecision.PROCEED_NOT_TERMINAL, decision)
                                }
                            }
                        }
                    }
                }
            }
        }
        assertEquals(32, count)

        // Live-slot escalation exception (L2): allowed even when saturated and degraded
        val registry = TombstoneRegistry(clock)
        val escalated = registry.evaluateAdmission(
            eventId = "LIVE_EVENT",
            frameClassification = IncomingFrameClassification.REAL,
            ownsLiveSlot = true,
            storageState = LedgerStorageState.DEGRADED_IO_ERROR
        )
        assertEquals(TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION, escalated)
    }

    @Test
    fun `D1 single-snapshot promotion does not fail when clock advances after first read`() {
        var snapshotCalls = 0
        val steppingClock = ClockSource {
            snapshotCalls++
            when (snapshotCalls) {
                1 -> ClockSnapshot(elapsedRealtimeMs = 1_000L, bootCount = 1) // recordTerminal
                2 -> ClockSnapshot(elapsedRealtimeMs = 960_999L, bootCount = 1) // evaluateAdmission (1 ms before expiry)
                else -> ClockSnapshot(elapsedRealtimeMs = 965_000L, bootCount = 1) // Past expiry if extra snapshots were taken
            }
        }
        val registry = TombstoneRegistry(clock = steppingClock, horizonMs = 960_000L)

        // Snapshot #1 at 1_000L -> deadline = 961_000L in testPool
        registry.recordTerminal("E_step", IncomingFrameClassification.TEST)
        assertEquals(1, snapshotCalls)

        // Snapshot #2 at 960_999L -> must use this single snapshot for contains, remove, and realPool.put
        val decision = registry.evaluateAdmission(
            eventId = "E_step",
            frameClassification = IncomingFrameClassification.REAL,
            ownsLiveSlot = false,
            storageState = LedgerStorageState.READY
        )
        assertEquals(2, snapshotCalls)
        assertEquals(TerminalDecision.REJECTED_TERMINAL, decision)
        val finalSnap = ClockSnapshot(elapsedRealtimeMs = 960_999L, bootCount = 1)
        assertFalse(registry.testPool.contains("E_step", finalSnap))
        assertTrue(registry.realPool.contains("E_step", finalSnap))
    }

    @Test
    fun `D2 expiration at promotion boundary continues admission instead of returning stale REJECTED_TERMINAL`() {
        val registry = TombstoneRegistry(clock)
        clock.set(elapsedMs = 1_000L, boots = 1)
        registry.recordTerminal("E_exp", IncomingFrameClassification.TEST) // deadline = 961_000L

        // Advance to exact expiration boundary (961_000L)
        clock.set(elapsedMs = 961_000L, boots = 1)
        val decision = registry.evaluateAdmission(
            eventId = "E_exp",
            frameClassification = IncomingFrameClassification.REAL,
            ownsLiveSlot = false,
            storageState = LedgerStorageState.READY
        )
        assertEquals(TerminalDecision.PROCEED_NOT_TERMINAL, decision)
        assertFalse(registry.testPool.contains("E_exp"))
        assertFalse(registry.realPool.contains("E_exp"))
    }

    @Test
    fun `D3 expired incoming duplicate against existing live tombstone preserves entry and FIFO order`() {
        val pool = TombstonePool(capacity = 3, clock = clock, horizonMs = 960_000L)
        clock.set(elapsedMs = 10_000L, boots = 1)

        pool.put("E1", DeadlineRecord(1, 10_000L, 970_000L, false))
        pool.put("E2", DeadlineRecord(1, 10_000L, 980_000L, false))
        pool.put("E3", DeadlineRecord(1, 10_000L, 970_000L, false))

        clock.set(elapsedMs = 20_000L, boots = 1)

        // Incoming same-boot record for E2 that is already expired at 20_000L
        val expiredSameBoot = DeadlineRecord(bootCount = 1, elapsedAtWriteMs = 1_000L, elapsedDeadlineMs = 15_000L, carryUsed = false)
        val res1 = pool.put("E2", expiredSameBoot)
        assertTrue(res1 is PutResult.Updated)
        assertEquals(980_000L, (res1 as PutResult.Updated).entry.deadline.elapsedDeadlineMs)

        // Incoming cross-boot record for E2 whose carry is already exhausted
        val exhaustedCrossBoot = DeadlineRecord(bootCount = 0, elapsedAtWriteMs = 1_000L, elapsedDeadlineMs = 961_000L, carryUsed = true)
        val res2 = pool.put("E2", exhaustedCrossBoot)
        assertTrue(res2 is PutResult.Updated)
        assertEquals(980_000L, (res2 as PutResult.Updated).entry.deadline.elapsedDeadlineMs)

        // Verify FIFO order is preserved: E1 is evicted first, then E2 (not E3)
        val ev1 = pool.put("E4", DeadlineRecord(1, 20_000L, 980_000L, false))
        assertEquals("E1", (ev1 as PutResult.Evicted).evicted.eventId)
        val ev2 = pool.put("E5", DeadlineRecord(1, 20_000L, 980_000L, false))
        assertEquals("E2", (ev2 as PutResult.Evicted).evicted.eventId)
    }

    @Test
    fun `R2 sticky carryUsed persists across repeated same-event updates and expires on next reboot`() {
        val registry = TombstoneRegistry(clock)

        // Boot 1: record E_carry
        clock.set(elapsedMs = 1_000L, boots = 1)
        registry.recordTerminal("E_carry", IncomingFrameClassification.REAL)
        assertFalse(registry.realPool.get("E_carry")!!.deadline.carryUsed)

        // Boot 2: first access grants carryUsed = true (deadline = 965_000L)
        clock.set(elapsedMs = 5_000L, boots = 2)
        assertTrue(registry.isTerminal("E_carry"))
        val carried = registry.realPool.get("E_carry")!!.deadline
        assertTrue(carried.carryUsed)
        assertEquals(965_000L, carried.elapsedDeadlineMs)

        // Boot 2 at 10_000L: repeated recordTerminal extends deadline to 970_000L but keeps carryUsed = true
        clock.set(elapsedMs = 10_000L, boots = 2)
        val dupResult = registry.recordTerminal("E_carry", IncomingFrameClassification.REAL)
        assertTrue(dupResult is PutResult.Updated)
        val afterRecordTerminal = registry.realPool.get("E_carry")!!.deadline
        assertEquals(970_000L, afterRecordTerminal.elapsedDeadlineMs)
        assertTrue(afterRecordTerminal.carryUsed)

        // Boot 2 at 20_000L: direct put with carryUsed = false also preserves carryUsed = true
        clock.set(elapsedMs = 20_000L, boots = 2)
        val directPut = registry.realPool.put("E_carry", DeadlineRecord(2, 20_000L, 980_000L, carryUsed = false))
        assertTrue(directPut is PutResult.Updated)
        val afterDirectPut = registry.realPool.get("E_carry")!!.deadline
        assertEquals(980_000L, afterDirectPut.elapsedDeadlineMs)
        assertTrue(afterDirectPut.carryUsed)

        // Boot 3: second reboot expires E_carry because carryUsed stayed true
        clock.set(elapsedMs = 1_000L, boots = 3)
        assertFalse(registry.isTerminal("E_carry"))
        assertNull(registry.realPool.get("E_carry"))
    }

    @Test
    fun `R3 REAL and TEST live-slot escalation under READY and degraded storage`() {
        val clockSource = FakeClock(elapsedRealtimeMs = 1_000L, bootCount = 1)
        val registry = TombstoneRegistry(
            clock = clockSource,
            horizonMs = 960_000L,
            realPool = TombstonePool(capacity = 1, clock = clockSource, horizonMs = 960_000L),
            testPool = TombstonePool(capacity = 1, clock = clockSource, horizonMs = 960_000L)
        )

        // Saturate both pools so unseen frames would be rejected for capacity
        registry.recordTerminal("R1", IncomingFrameClassification.REAL)
        registry.recordTerminal("R2", IncomingFrameClassification.REAL)
        registry.recordTerminal("T1", IncomingFrameClassification.TEST)
        registry.recordTerminal("T2", IncomingFrameClassification.TEST)
        assertTrue(registry.realPool.isSaturated())
        assertTrue(registry.testPool.isSaturated())

        val degradedStates = listOf(
            LedgerStorageState.DEGRADED_PARTIAL_CORRUPTION,
            LedgerStorageState.DEGRADED_FILE_CORRUPTION,
            LedgerStorageState.DEGRADED_IO_ERROR
        )

        // 1. REAL with live slot proceeds in both READY and all degraded states
        assertEquals(
            TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION,
            registry.evaluateAdmission("LIVE_REAL", IncomingFrameClassification.REAL, ownsLiveSlot = true, storageState = LedgerStorageState.READY)
        )
        for (degraded in degradedStates) {
            assertEquals(
                TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION,
                registry.evaluateAdmission("LIVE_REAL", IncomingFrameClassification.REAL, ownsLiveSlot = true, storageState = degraded)
            )
        }

        // 2. TEST with live slot proceeds when storage is READY
        assertEquals(
            TerminalDecision.PROCEED_LIVE_SLOT_ESCALATION,
            registry.evaluateAdmission("LIVE_TEST", IncomingFrameClassification.TEST, ownsLiveSlot = true, storageState = LedgerStorageState.READY)
        )

        // 3. TEST with live slot is rejected with REJECTED_DEGRADED_TEST_ALERT when storage is degraded
        for (degraded in degradedStates) {
            assertEquals(
                TerminalDecision.REJECTED_DEGRADED_TEST_ALERT,
                registry.evaluateAdmission("LIVE_TEST", IncomingFrameClassification.TEST, ownsLiveSlot = true, storageState = degraded)
            )
        }
    }

    @Test
    fun `R5 registry and pool horizon propagation and mismatch rejection`() {
        val customRegistry = TombstoneRegistry(clock = clock, horizonMs = 60_000L)
        assertEquals(60_000L, customRegistry.horizonMs)
        assertEquals(60_000L, customRegistry.realPool.horizonMs)
        assertEquals(60_000L, customRegistry.testPool.horizonMs)

        clock.set(elapsedMs = 5_000L, boots = 1)
        customRegistry.recordTerminal("E_short", IncomingFrameClassification.REAL)
        assertEquals(65_000L, customRegistry.realPool.get("E_short")!!.deadline.elapsedDeadlineMs)

        // Non-positive horizon rejected
        try {
            TombstoneRegistry(clock = clock, horizonMs = 0L)
            fail("Expected IllegalArgumentException for horizonMs = 0")
        } catch (_: IllegalArgumentException) {}

        // Mismatched realPool horizon rejected
        try {
            TombstoneRegistry(
                clock = clock,
                horizonMs = 60_000L,
                realPool = TombstonePool(capacity = 10, clock = clock, horizonMs = 120_000L)
            )
            fail("Expected IllegalArgumentException for mismatched realPool.horizonMs")
        } catch (_: IllegalArgumentException) {}

        // Mismatched testPool horizon rejected
        try {
            TombstoneRegistry(
                clock = clock,
                horizonMs = 60_000L,
                testPool = TombstonePool(capacity = 10, clock = clock, horizonMs = 120_000L)
            )
            fail("Expected IllegalArgumentException for mismatched testPool.horizonMs")
        } catch (_: IllegalArgumentException) {}
    }
}
