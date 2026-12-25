package com.hiddenoutlier.walksync

import com.hiddenoutlier.walksync.core.TreadmillDataParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {
    @Test fun firstPacketOfRecordedWalk() {
        // 35 s into the walk at 2.4 km/h: 10 m, 1 kcal, 38 steps.
        val d = TreadmillDataParser.parse(Fixtures.hex("8424f0000a000001000000002300260000"))!!
        assertEquals(0x2484, d.flags)
        assertEquals(2.4, d.speedKmh!!, 1e-9)
        assertEquals(10, d.distanceM)
        assertEquals(1, d.energyKcal)
        assertEquals(35, d.elapsedS)
        assertEquals(38, d.steps)
        assertFalse(d.truncated)
    }

    @Test fun recordedWalkEndsWithTheDisplayedTotals() {
        // The treadmill display showed 4:38, 0.19 mi, 21 kcal, 488 steps.
        val last = Fixtures.load("walk-z3c-mid-connect-488-steps.jsonl").map { TreadmillDataParser.parse(it.bytes)!! }.last()
        assertEquals(488, last.steps)
        assertEquals(278, last.elapsedS)
        assertEquals(300, last.distanceM)
        assertEquals(21, last.energyKcal)
        assertEquals(0.0, last.speedKmh!!, 0.0)
    }

    @Test fun everyRecordedPacketParsesCompletely() {
        for (name in listOf("walk-z3c-mid-connect-488-steps.jsonl", "idle-z3c.jsonl")) {
            val packets = Fixtures.load(name)
            assertTrue(packets.size > 20)
            packets.forEach { p ->
                val d = TreadmillDataParser.parse(p.bytes)!!
                assertFalse(d.truncated)
                assertNotNull(d.steps)
            }
        }
    }

    @Test fun shortAndMalformedPacketsNeverThrow() {
        assertNull(TreadmillDataParser.parse(ByteArray(0)))
        assertNull(TreadmillDataParser.parse(byteArrayOf(0x84.toByte())))
        // Flags say speed follows, but it doesn't.
        assertTrue(TreadmillDataParser.parse(Fixtures.hex("8424"))!!.truncated)
        // Cut off in the middle of the step field: steps must not be read from the wrong bytes.
        val cut = TreadmillDataParser.parse(Fixtures.hex("8424f0000a0000010000000023002600"))!!
        assertTrue(cut.truncated)
        assertNull(cut.steps)
        assertEquals(35, cut.elapsedS)
        // Random bytes of every length.
        val rnd = java.util.Random(1)
        repeat(2000) { TreadmillDataParser.parse(ByteArray(rnd.nextInt(24)).also(rnd::nextBytes)) }
    }

    @Test fun moreDataFlagMeansNoSpeedField() {
        // Bit 0 set: no speed; next comes distance (flag 0x0004).
        val d = TreadmillDataParser.parse(Fixtures.hex("0500640000"))!!
        assertNull(d.speedKmh)
        assertEquals(100, d.distanceM)
    }

    @Test fun packetWithoutStepFieldHasNoSteps() {
        val d = TreadmillDataParser.parse(Fixtures.hex("0004f0002300"))!! // speed + elapsed only
        assertNull(d.steps)
        assertEquals(35, d.elapsedS)
    }
}
