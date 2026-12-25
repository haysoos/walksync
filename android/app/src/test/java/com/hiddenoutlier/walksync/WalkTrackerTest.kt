package com.hiddenoutlier.walksync

import com.hiddenoutlier.walksync.core.Counters
import com.hiddenoutlier.walksync.core.TrackerState
import com.hiddenoutlier.walksync.core.TreadmillData
import com.hiddenoutlier.walksync.core.TreadmillDataParser
import com.hiddenoutlier.walksync.core.WalkEvent
import com.hiddenoutlier.walksync.core.WalkTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalkTrackerTest {
    private val t0 = 1_766_600_000_000L
    private val twoMin = 120_000L
    private var n = 0
    private fun tracker(state: TrackerState = TrackerState(null, null)) = WalkTracker(twoMin, { "walk${++n}" }, state)
    private fun pkt(speed: Double, steps: Int, dist: Int, elapsed: Int) =
        TreadmillData(0x2484, speed, dist, elapsed, steps, 0)

    private fun WalkTracker.ended(events: List<WalkEvent>) = events.filterIsInstance<WalkEvent.Ended>().map { it.walk }

    @Test fun recordedWalkJoinedMidWalkGivesOneWalkMatchingTheDisplay() {
        val tr = tracker()
        val all = mutableListOf<WalkEvent>()
        for (p in Fixtures.load("walk-z3c-mid-connect-488-steps.jsonl")) all += tr.onPacket(t0 + p.tMs, TreadmillDataParser.parse(p.bytes)!!)
        all += tr.onTick(t0 + 260_000 + twoMin)
        val started = all.filterIsInstance<WalkEvent.Started>()
        val ended = tr.ended(all)
        assertEquals(1, started.size)
        assertEquals(1, ended.size)
        val w = ended.single()
        assertEquals(Counters(488, 300, 278), w.totals)
        // Connected 35 s into the walk (first packet at 5.1 s): the start is back-dated by the treadmill's clock.
        assertEquals(t0 + 5_103 - 35_000, w.startMs)
        // Ends when the belt last moved, not when the timeout fired.
        assertTrue(w.endMs in (t0 + 248_000)..(t0 + 261_000))
    }

    @Test fun duplicatePacketsChangeNothing() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 10, 10, 10))
        val dup = tr.onPacket(t0 + 100, pkt(3.0, 10, 10, 10))
        // Only lastMoveMs may advance (the belt is moving); the totals stay the same.
        dup.forEach { assertEquals(Counters(10, 10, 10), it.walk.totals) }
        assertEquals(Counters(10, 10, 10), tr.open!!.totals)
    }

    @Test fun counterResetEndsTheWalkAndStartsANewOne() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 60_000, pkt(3.0, 100, 80, 60))
        val ev = tr.onPacket(t0 + 61_000, pkt(3.0, 2, 0, 1)) // treadmill started a new session
        assertEquals(Counters(100, 80, 60), tr.ended(ev).single().totals)
        assertEquals(Counters(2, 0, 1), tr.open!!.totals)
    }

    @Test fun reconnectMidWalkContinuesTheSameWalkWithoutDoubleCounting() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 30_000, pkt(3.0, 50, 30, 30))
        val id = tr.open!!.id
        // Connection lost for 40 s (< end timeout); the treadmill kept counting.
        tr.onTick(t0 + 70_000)
        val ev = tr.onPacket(t0 + 70_000, pkt(3.0, 120, 70, 70))
        assertEquals(id, tr.open!!.id)
        assertTrue(tr.ended(ev).isEmpty())
        assertEquals(Counters(120, 70, 70), tr.open!!.totals)
    }

    @Test fun longDropEndsTheWalkThenTheRestBecomesASecondWalkWithNoOverlap() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 30_000, pkt(3.0, 50, 30, 30))
        val first = tr.ended(tr.onTick(t0 + 30_000 + twoMin)).single()
        assertEquals(50, first.totals.steps)
        // Reconnect while still walking: only steps after the first walk count.
        tr.onPacket(t0 + 200_000, pkt(3.0, 300, 200, 200))
        val second = tr.open!!
        assertEquals(Counters(250, 170, 170), second.totals)
        assertEquals(first.totals.steps + second.totals.steps, 300)
    }

    @Test fun pauseShorterThanTimeoutKeepsOneWalk() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 60_000, pkt(3.0, 100, 50, 60))
        for (s in 1..60) assertTrue(tr.ended(tr.onPacket(t0 + 60_000 + s * 1000L, pkt(0.0, 100, 50, 60))).isEmpty())
        tr.onPacket(t0 + 125_000, pkt(3.0, 110, 55, 65))
        assertEquals(Counters(110, 55, 65), tr.open!!.totals)
    }

    @Test fun walkEndsAfterTheBeltIsStoppedForTheTimeout() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 60_000, pkt(3.0, 100, 50, 60))
        var ended = emptyList<com.hiddenoutlier.walksync.core.Walk>()
        for (s in 1..130) ended = ended + tr.ended(tr.onPacket(t0 + 60_000 + s * 1000L, pkt(0.0, 100, 50, 60)))
        assertEquals(1, ended.size)
        assertEquals(t0 + 60_000, ended.single().endMs)
        assertNull(tr.open)
    }

    @Test fun beltRestartAfterAnEndedWalkWithoutResetCountsOnlyNewSteps() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 60_000, pkt(3.0, 100, 50, 60))
        tr.onTick(t0 + 60_000 + twoMin)
        tr.onPacket(t0 + 400_000, pkt(3.0, 101, 50, 61))
        tr.onPacket(t0 + 460_000, pkt(3.0, 180, 90, 120))
        assertEquals(Counters(80, 40, 60), tr.open!!.totals)
    }

    @Test fun restartAfterACrashRestoresTheWalk() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 30_000, pkt(3.0, 50, 30, 30))
        val restored = tracker(tr.state) // what the service reloads from Room and preferences
        restored.onPacket(t0 + 40_000, pkt(3.0, 65, 40, 40))
        assertEquals(tr.open!!.id, restored.open!!.id)
        assertEquals(Counters(65, 40, 40), restored.open!!.totals)
    }

    @Test fun restartAfterAnEndedWalkDoesNotRecountIt() {
        val tr = tracker()
        tr.onPacket(t0, pkt(3.0, 0, 0, 0))
        tr.onPacket(t0 + 30_000, pkt(3.0, 50, 30, 30))
        tr.onTick(t0 + 30_000 + twoMin)
        val restored = tracker(TrackerState(null, tr.lastSeen))
        restored.onPacket(t0 + 300_000, pkt(3.0, 60, 35, 40))
        assertEquals(Counters(10, 5, 10), restored.open!!.totals)
    }

    @Test fun noStepFieldMeansNoWalkIsInvented() {
        val tr = tracker()
        val ev = tr.onPacket(t0, TreadmillData(0x0004, speedKmh = 3.0, elapsedS = 30))
        assertTrue(ev.isEmpty())
        assertNull(tr.open)
    }

    @Test fun idleTreadmillStartsNoWalk() {
        val tr = tracker()
        for (p in Fixtures.load("idle-z3c.jsonl")) assertTrue(tr.onPacket(t0 + p.tMs, TreadmillDataParser.parse(p.bytes)!!).isEmpty())
        assertNull(tr.open)
    }
}
