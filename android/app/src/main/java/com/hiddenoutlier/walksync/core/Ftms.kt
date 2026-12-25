package com.hiddenoutlier.walksync.core

import java.util.UUID

/** Bluetooth SIG Fitness Machine Service UUIDs used by the WalkingPad, plus the standard CCCD descriptor. */
object Ftms {
    val SERVICE: UUID = UUID.fromString("00001826-0000-1000-8000-00805f9b34fb")
    val TREADMILL_DATA: UUID = UUID.fromString("00002acd-0000-1000-8000-00805f9b34fb")
    val CONTROL_POINT: UUID = UUID.fromString("00002ad9-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val MACHINE_STATUS: UUID = UUID.fromString("00002ada-0000-1000-8000-00805f9b34fb")
    val SPEED_RANGE: UUID = UUID.fromString("00002ad4-0000-1000-8000-00805f9b34fb")

    /** KingSmith supplement service (vendor channel). Used only for unlock and manual mode, see BeltCommands. */
    val SUPPLEMENT_SERVICE: UUID = UUID.fromString("24e2521c-f63b-48ed-85be-c5330a00fdf7")
    val SUPPLEMENT_NOTIFY: UUID = UUID.fromString("24e2521c-f63b-48ed-85be-c5330b00fdf7")
    val SUPPLEMENT_WRITE: UUID = UUID.fromString("24e2521c-f63b-48ed-85be-c5330d00fdf7")
}

/** One Treadmill Data packet. Null fields were not in the packet. */
data class TreadmillData(
    val flags: Int,
    val speedKmh: Double? = null,
    val distanceM: Int? = null,
    val elapsedS: Int? = null,
    val steps: Int? = null,
    val energyKcal: Int? = null,
    val truncated: Boolean = false,
)

/**
 * Parses the FTMS Treadmill Data characteristic (0x2ACD). Field order and sizes follow the Fitness Machine Service
 * spec. KingSmith adds flag bit 13 (0x2000): uint16 LE step count + 1 padding byte (documented by
 * mcdax/walkingpad-controller, MIT). Never throws: a packet too short for a flagged field is marked truncated and
 * parsing stops there, so no field is read from the wrong offset.
 */
object TreadmillDataParser {
    private const val MORE_DATA = 0x0001
    private const val STEPS = 0x2000

    // (flag bit, size in bytes) after flags and speed, in spec order.
    private val FIELDS = listOf(
        0x0002 to 2, // average speed
        0x0004 to 3, // total distance (uint24, m)
        0x0008 to 4, // inclination + ramp angle
        0x0010 to 4, // elevation gain +/-
        0x0020 to 1, // instantaneous pace
        0x0040 to 1, // average pace
        0x0080 to 5, // expended energy: total, per hour, per minute
        0x0100 to 1, // heart rate
        0x0200 to 1, // metabolic equivalent
        0x0400 to 2, // elapsed time (s)
        0x0800 to 2, // remaining time
        0x1000 to 4, // force on belt + power
        STEPS to 3,  // KingSmith: steps uint16 + pad
    )

    fun parse(b: ByteArray): TreadmillData? {
        if (b.size < 2) return null
        val flags = u16(b, 0)
        var off = 2
        var speed: Double? = null
        var distance: Int? = null
        var elapsed: Int? = null
        var steps: Int? = null
        var energy: Int? = null
        var truncated = false
        // Spec: "More Data" = 0 means Instantaneous Speed (uint16, 0.01 km/h) is present.
        if (flags and MORE_DATA == 0) {
            if (off + 2 > b.size) return TreadmillData(flags, truncated = true)
            speed = u16(b, off) / 100.0
            off += 2
        }
        for ((bit, size) in FIELDS) {
            if (flags and bit == 0) continue
            if (off + size > b.size) { truncated = true; break }
            when (bit) {
                0x0004 -> distance = (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
                    ((b[off + 2].toInt() and 0xff) shl 16)
                0x0080 -> energy = u16(b, off)
                0x0400 -> elapsed = u16(b, off)
                STEPS -> steps = u16(b, off)
            }
            off += size
        }
        return TreadmillData(flags, speed, distance, elapsed, steps, energy, truncated)
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
}
