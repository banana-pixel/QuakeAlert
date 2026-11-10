// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.data.local

import id.web.quakealert.domain.DeadlineRecord
import id.web.quakealert.domain.IncomingFrameClassification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLedgerSerializerTest {

    @Test
    fun `round-trip entry encoding preserves exact eventId including whitespace pipes slashes and query chars`() {
        val specialIds = listOf(
            "EVENT-1",
            " EVENT-1 ",
            "EVENT|WITH|PIPES|123",
            "quake/2026/11/08?rev=2#frag",
            "  \t leading-and-trailing \t  "
        )

        for ((idx, id) in specialIds.withIndex()) {
            val original = PersistedTombstoneRecord(
                orderIndex = idx.toLong() + 1L,
                eventId = id,
                classification = if (idx % 2 == 0) IncomingFrameClassification.REAL else IncomingFrameClassification.TEST,
                deadline = DeadlineRecord(
                    bootCount = 3,
                    elapsedAtWriteMs = 10_000L,
                    elapsedDeadlineMs = 970_000L,
                    carryUsed = idx % 2 == 1,
                ),
            )
            val encoded = TerminalLedgerSerializer.encodeEntry(original)
            val decoded = TerminalLedgerSerializer.decodeSingleEntry(encoded)
            assertNotNull("Failed to decode entry for id '$id'", decoded)
            assertEquals(original, decoded)
            assertEquals(id, decoded!!.eventId)
        }
    }

    @Test
    fun `decodeEntries quarantines malformed lines while preserving valid siblings in ascending orderIndex order`() {
        val r1 = PersistedTombstoneRecord(
            orderIndex = 20L,
            eventId = "E_second",
            classification = IncomingFrameClassification.REAL,
            deadline = DeadlineRecord(1, 2_000L, 962_000L, false),
        )
        val r2 = PersistedTombstoneRecord(
            orderIndex = 5L,
            eventId = "E_first",
            classification = IncomingFrameClassification.TEST,
            deadline = DeadlineRecord(1, 1_000L, 961_000L, true),
        )

        val rawSet = linkedSetOf(
            TerminalLedgerSerializer.encodeEntry(r1),
            "corrupt_line_without_delimiters",
            "v1|not_a_number|REAL|1|1000|961000|false|E_bad_order",
            "v1|-1|REAL|1|1000|961000|false|E_neg_order",
            "v1|10|UNKNOWN_CLASS|1|1000|961000|false|E_bad_class",
            "v1|10|REAL|-2|1000|961000|false|E_bad_boot",
            "v1|10|REAL|1|5000|1000|false|E_deadline_before_write",
            "v1|10|REAL|1|1000|961000|not_a_bool|E_bad_bool",
            "v1|10|REAL|1|1000|961000|false|   ",
            "v2|10|REAL|1|1000|961000|false|E_wrong_version",
            TerminalLedgerSerializer.encodeEntry(r2),
        )

        val result = TerminalLedgerSerializer.decodeEntries(rawSet)
        assertTrue(result.hadMalformedEntries)
        assertEquals(listOf(r2, r1), result.entries)
    }

    @Test
    fun `round-trip deadline encoding and malformed deadline rejection`() {
        val valid = DeadlineRecord(
            bootCount = -1,
            elapsedAtWriteMs = 50_000L,
            elapsedDeadlineMs = 1_010_000L,
            carryUsed = true,
        )
        val encoded = TerminalLedgerSerializer.encodeDeadline(valid)
        assertEquals(valid, TerminalLedgerSerializer.decodeDeadline(encoded))

        assertNull(TerminalLedgerSerializer.decodeDeadline(""))
        assertNull(TerminalLedgerSerializer.decodeDeadline("v2|-1|50000|1010000|true"))
        assertNull(TerminalLedgerSerializer.decodeDeadline("v1|-2|50000|1010000|true"))
        assertNull(TerminalLedgerSerializer.decodeDeadline("v1|1|50000|10000|true"))
        assertNull(TerminalLedgerSerializer.decodeDeadline("v1|1|50000|1010000|maybe"))
        assertNull(TerminalLedgerSerializer.decodeDeadline("v1|1|50000|1010000|true|extra"))
    }

    @Test
    fun `empty set decodes cleanly without malformed flag`() {
        val result = TerminalLedgerSerializer.decodeEntries(emptySet())
        assertFalse(result.hadMalformedEntries)
        assertTrue(result.entries.isEmpty())
    }
}
