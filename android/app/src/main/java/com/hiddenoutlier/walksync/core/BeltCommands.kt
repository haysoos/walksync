package com.hiddenoutlier.walksync.core

import kotlin.math.roundToInt

/**
 * The exact bytes of every belt command the app can send (SAFETY_PLAN.md rule 3). [GattPolicy] accepts only these.
 *
 * FTMS Control Point (0x2AD9): request control, start, pause, stop, set target speed.
 * KingSmith supplement channel: unlock and switch to manual mode, which the KS-Z3C needs before it accepts any FTMS
 * command. Both were copied from a KS Fit capture (fixtures/ksfit-control-z3c.jsonl); neither moves the belt.
 */
object BeltCommands {
    val REQUEST_CONTROL = byteArrayOf(0x00)
    val START = byteArrayOf(0x07)
    val STOP = byteArrayOf(0x08, 0x01)
    val PAUSE = byteArrayOf(0x08, 0x02)
    const val OP_SET_SPEED: Byte = 0x02

    /** Set target speed, uint16 little-endian in 0.01 km/h. Callers clamp first; the policy checks again. */
    fun setSpeed(kmh: Double): ByteArray {
        val v = (kmh * 100).roundToInt()
        return byteArrayOf(OP_SET_SPEED, (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
    }

    fun speedOf(cmd: ByteArray): Double? =
        if (cmd.size == 3 && cmd[0] == OP_SET_SPEED) ((cmd[1].toInt() and 0xFF) or ((cmd[2].toInt() and 0xFF) shl 8)) / 100.0 else null

    val MANUAL_MODE = byteArrayOf(0x75, 0x01, 0x01, 0x01, 0x78)

    /** 71 00 05 [r] [u32le(key + r)] [checksum]; key = the last four characters of the BLE name, little-endian. */
    fun unlock(bleName: String, r: Int): ByteArray? {
        if (bleName.length < 4 || r !in 0..254) return null
        val tail = bleName.takeLast(4)
        if (tail.any { it.code > 0x7F }) return null
        var key = 0L
        for (i in 3 downTo 0) key = (key shl 8) or tail[i].code.toLong()
        val v = (key + r) and 0xFFFFFFFFL
        val body = byteArrayOf(0x71, 0x00, 0x05, r.toByte(),
            (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())
        return body + byteArrayOf((body.sumOf { it.toInt() and 0xFF } and 0xFF).toByte())
    }

    /** Control Point indication: 80 [opcode] [result]. Result 01 = success. */
    fun isSuccessFor(indication: ByteArray, opcode: Byte): Boolean =
        indication.size >= 3 && indication[0] == 0x80.toByte() && indication[1] == opcode && indication[2] == 0x01.toByte()
}

/** The treadmill's Supported Speed Range characteristic (0x2AD4): min, max, increment, uint16 LE in 0.01 km/h. */
data class SpeedRange(val minKmh: Double, val maxKmh: Double, val stepKmh: Double) {
    companion object {
        fun parse(b: ByteArray): SpeedRange? {
            if (b.size < 6) return null
            fun u16(i: Int) = ((b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)) / 100.0
            val r = SpeedRange(u16(0), u16(2), u16(4))
            return r.takeIf { it.minKmh > 0 && it.maxKmh > it.minKmh && it.maxKmh <= 25.0 && it.stepKmh > 0 }
        }
    }
}

/** mph on screen, 0.1 km/h steps on the wire (KS Fit converts the same way: 4.0 mph is sent as 6.4 km/h). */
object SpeedMath {
    const val KM_PER_MILE = 1.609344

    fun kmhToMph(kmh: Double) = kmh / KM_PER_MILE

    /** Rounds mph to one decimal (what the screen shows). */
    fun roundMph(mph: Double) = (mph * 10).roundToInt() / 10.0

    /** The 0.1 km/h step the treadmill gets for [mph]. */
    fun mphToKmh(mph: Double) = (mph * KM_PER_MILE * 10).roundToInt() / 10.0

    /**
     * Limits in mph for the + and - buttons: the treadmill's own range (rounded inward so the km/h value stays
     * inside it) and the owner's maximum, which can only lower the top.
     */
    fun limitsMph(range: SpeedRange, ownerMaxMph: Double?): ClosedFloatingPointRange<Double> {
        var lo = roundMph(kmhToMph(range.minKmh)); while (mphToKmh(lo) < range.minKmh - 1e-9) lo = roundMph(lo + 0.1)
        var hi = roundMph(kmhToMph(range.maxKmh)); while (mphToKmh(hi) > range.maxKmh + 1e-9) hi = roundMph(hi - 0.1)
        if (ownerMaxMph != null) hi = minOf(hi, roundMph(ownerMaxMph))
        return lo..maxOf(lo, hi)
    }

    fun clampMph(mph: Double, limits: ClosedFloatingPointRange<Double>) = roundMph(mph.coerceIn(limits.start, limits.endInclusive))
}
