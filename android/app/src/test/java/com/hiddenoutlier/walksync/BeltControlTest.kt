package com.hiddenoutlier.walksync

import com.hiddenoutlier.walksync.control.BeltController
import com.hiddenoutlier.walksync.control.BeltTransport
import com.hiddenoutlier.walksync.control.Channel
import com.hiddenoutlier.walksync.core.BeltCommands
import com.hiddenoutlier.walksync.core.SpeedMath
import com.hiddenoutlier.walksync.core.SpeedRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A KS-Z3C as recorded in the bench test: needs unlock, refuses stop while moving, slows ~0.8 km/h per second. */
private class FakePad(private val scope: CoroutineScope, private val clock: () -> Long) : BeltTransport {
    lateinit var ctl: BeltController
    var connected = true
    val sent = mutableListOf<Pair<Long, String>>()
    var speed = 0.0
    private var unlocked = false
    private var manual = false

    fun hex() = sent.map { it.second }

    override suspend fun write(channel: Channel, bytes: ByteArray): Boolean {
        if (!connected) return false
        sent += clock() to bytes.toHex()
        if (channel == Channel.SUPPLEMENT) {
            when {
                bytes[0] == 0x71.toByte() -> { unlocked = true; reply { ctl.onSupplement("718000f1".hexToBytes()) } }
                bytes.contentEquals(BeltCommands.MANUAL_MODE) && unlocked -> { manual = true; reply { ctl.onSupplement("7581020100f9".hexToBytes()) } }
            }
            return true
        }
        val op = bytes[0]
        val ok = manual
        val result = when {
            op == 0x00.toByte() -> 1
            !ok -> 5
            bytes.contentEquals(BeltCommands.START) -> { scope.launch { delay(4_000); belt(1.6) }; 1 }
            bytes.contentEquals(BeltCommands.PAUSE) -> { scope.launch { while (speed > 0) { delay(1_000); belt(maxOf(0.0, speed - 0.8)) } }; 1 }
            bytes.contentEquals(BeltCommands.STOP) -> if (speed > 0) 5 else 1
            op == BeltCommands.OP_SET_SPEED -> if (speed > 0) { scope.launch { delay(800); belt(BeltCommands.speedOf(bytes)!!) }; 1 } else 5
            else -> 2
        }
        reply { ctl.onControlPoint(byteArrayOf(0x80.toByte(), op, result.toByte())) }
        return true
    }

    fun belt(kmh: Double) { speed = kmh; if (connected) ctl.onSpeed(kmh) }
    private fun reply(f: () -> Unit) { scope.launch { delay(100); if (connected) f() } }
}

class BeltControlTest {
    private val range = SpeedRange(1.6, 6.4, 0.1)
    private val name = "KS-EW-ZC3"

    private fun TestScope.setup(ownerMax: Double? = null): Pair<FakePad, BeltController> {
        val pad = FakePad(backgroundScope) { testScheduler.currentTime }
        val ctl = BeltController(backgroundScope, pad) { testScheduler.currentTime }
        pad.ctl = ctl
        ctl.onConnected(range, ownerMax)
        pad.belt(0.0)
        return pad to ctl
    }

    private fun TestScope.startBelt(pad: FakePad, ctl: BeltController) {
        ctl.start(name)
        advanceTimeBy(6_000); runCurrent()
        assertTrue(ctl.state.value.moving)
        pad.sent.clear()
    }

    @Test fun startUnlocksSwitchesToManualThenStarts() = runTest {
        val (pad, ctl) = setup()
        assertTrue(ctl.state.value.canStart)
        ctl.start(name)
        advanceTimeBy(6_000); runCurrent()
        val h = pad.hex()
        assertTrue(h[0].startsWith("710005"))
        assertEquals(listOf("7501010178", "00", "07"), h.drop(1))
        assertTrue(ctl.state.value.moving)
        assertFalse(ctl.state.value.starting)
    }

    @Test fun speedButtonsWaitUntilTheBeltMoves() = runTest {
        val (pad, ctl) = setup()
        ctl.nudge(0.1)
        advanceUntilIdle()
        assertTrue(pad.sent.isEmpty())
        assertFalse(ctl.state.value.speedButtonsEnabled)
    }

    @Test fun tapsAreTenthsOfAMphRoundedToTheTreadmillsSteps() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl) // 1.6 km/h = 1.0 mph
        ctl.nudge(0.1)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("00", BeltCommands.setSpeed(1.8).toHex()), pad.hex()) // 1.1 mph = 1.77 km/h -> 1.8
        assertEquals(1.1, ctl.state.value.requestedMph!!, 1e-9)
    }

    @Test fun rapidTapsCoalesceAndAreRateLimited() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        repeat(10) { ctl.nudge(0.1); advanceTimeBy(50) }
        advanceTimeBy(5_000); runCurrent()
        val speeds = pad.sent.filter { it.second.startsWith("02") }
        assertTrue("coalesced: ${speeds.size}", speeds.size < 10)
        assertEquals(BeltCommands.setSpeed(SpeedMath.mphToKmh(2.0)).toHex(), speeds.last().second)
        speeds.zipWithNext().forEach { (a, b) -> assertTrue(b.first - a.first >= BeltController.MIN_SPEED_GAP_MS) }
    }

    @Test fun holdStepsAreClampedToTheTreadmillMaximum() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        repeat(12) { ctl.nudge(0.5); advanceTimeBy(600) }
        advanceTimeBy(3_000); runCurrent()
        assertEquals(4.0, ctl.state.value.requestedMph!!, 1e-9)
        assertEquals(BeltCommands.setSpeed(6.4).toHex(), pad.hex().last())
        for (h in pad.hex().filter { it.startsWith("02") }) assertTrue(BeltCommands.speedOf(h.hexToBytes())!! <= 6.4)
        repeat(12) { ctl.nudge(-0.5); advanceTimeBy(600) }
        advanceTimeBy(3_000); runCurrent()
        assertEquals(1.0, ctl.state.value.requestedMph!!, 1e-9)
        assertEquals(BeltCommands.setSpeed(1.6).toHex(), pad.hex().last())
    }

    @Test fun ownerMaximumCapsTheSpeed() = runTest {
        val (pad, ctl) = setup(ownerMax = 3.0)
        startBelt(pad, ctl)
        repeat(10) { ctl.nudge(0.5); advanceTimeBy(600) }
        advanceTimeBy(3_000); runCurrent()
        assertEquals(3.0, ctl.state.value.requestedMph!!, 1e-9)
        assertEquals(BeltCommands.setSpeed(4.8).toHex(), pad.hex().last())
    }

    @Test fun stopPausesFirstThenStopsAtZero() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        ctl.stop(name)
        advanceTimeBy(20_000); runCurrent()
        val h = pad.hex()
        assertEquals(listOf("00", "0802", "00", "0801"), h)
        assertFalse(ctl.state.value.moving)
        assertFalse(ctl.state.value.stopping)
        val stopAt = pad.sent.last().first
        assertTrue(stopAt > 0)
    }

    @Test fun stopCancelsAPendingSpeedChange() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        ctl.nudge(0.5)
        ctl.stop(name)
        advanceTimeBy(20_000); runCurrent()
        val afterPause = pad.hex().dropWhile { it != "0802" }
        assertTrue(afterPause.none { it.startsWith("02") })
        assertFalse(pad.speed > 0)
    }

    @Test fun nothingIsSentOrQueuedWhileDisconnected() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        pad.connected = false
        ctl.onDisconnected()
        ctl.nudge(0.1); ctl.start(name); ctl.stop(name)
        advanceUntilIdle()
        assertTrue(pad.sent.isEmpty())
        assertNotNull(ctl.state.value.message) // "use the remote"
        // Reconnect: nothing is resent on its own.
        pad.connected = true
        ctl.onConnected(range, null)
        pad.belt(2.4)
        advanceTimeBy(10_000); runCurrent()
        assertTrue(pad.sent.isEmpty())
    }

    @Test fun droppingWhileTheBeltRunsRaisesTheAlarmUntilAcknowledged() = runTest {
        val (pad, ctl) = setup()
        startBelt(pad, ctl)
        ctl.onDisconnected()
        assertTrue(ctl.state.value.lostWhileRunning)
        ctl.onConnected(range, null) // still raised after reconnecting
        assertTrue(ctl.state.value.lostWhileRunning)
        ctl.acknowledgeAlarm()
        assertFalse(ctl.state.value.lostWhileRunning)
    }

    @Test fun noAlarmWhenStoppedOrClosedOnPurpose() = runTest {
        val (_, ctl) = setup()
        ctl.onDisconnected()
        assertFalse(ctl.state.value.lostWhileRunning)
        val (pad2, ctl2) = setup()
        startBelt(pad2, ctl2)
        ctl2.onDisconnected(intentional = true)
        assertFalse(ctl2.state.value.lostWhileRunning)
    }

    @Test fun noControlWithoutASpeedRange() = runTest {
        val pad = FakePad(backgroundScope) { testScheduler.currentTime }
        val ctl = BeltController(backgroundScope, pad) { testScheduler.currentTime }
        pad.ctl = ctl
        ctl.onConnected(null, null)
        pad.belt(0.0)
        ctl.start(name)
        advanceUntilIdle()
        assertTrue(pad.sent.isEmpty())
    }

    @Test fun mphConversion() {
        assertEquals(3.2, SpeedMath.mphToKmh(2.0), 1e-9)
        assertEquals(6.4, SpeedMath.mphToKmh(4.0), 1e-9)
        assertEquals(4.0, SpeedMath.mphToKmh(2.5), 1e-9) // KS Fit preset 2.5 mph went out as 4.0 km/h
        assertEquals(6.0, SpeedMath.mphToKmh(3.7), 1e-9) // and 3.7 mph as 6.0 km/h
        val l = SpeedMath.limitsMph(range, null)
        assertEquals(1.0, l.start, 1e-9); assertEquals(4.0, l.endInclusive, 1e-9)
        // Every 0.1 mph step maps to a distinct km/h value inside the range.
        val steps = (10..40).map { SpeedMath.mphToKmh(it / 10.0) }
        assertEquals(steps.size, steps.toSet().size)
        assertTrue(steps.all { it in 1.6..6.4 })
        assertEquals(SpeedRange(1.6, 6.4, 0.1), SpeedRange.parse("a00080020a00".hexToBytes()))
    }
}
