package com.hiddenoutlier.walksync.core

import java.util.UUID

/**
 * Every write this app may send to the treadmill, and nothing else. The BLE code calls [checkDescriptorWrite] or
 * [checkCharacteristicWrite] immediately before each write; a unit test checks the source for that.
 *
 * Read-only (belt control off, the default): only the "enable notifications" request (01 00) on the Treadmill Data
 * CCCD. It asks the treadmill to send its live data and changes nothing on the machine.
 *
 * Belt control on (SAFETY_PLAN.md, approved by the owner): additionally
 *  - CCCD subscriptions to Fitness Machine Status and the KingSmith supplement notify channel (01 00), and
 *    indications on the Control Point (02 00), so the app sees the treadmill's answers;
 *  - on the Control Point, exactly: request control (00), start (07), stop (08 01), pause (08 02) and set target
 *    speed (02 + uint16) inside the treadmill's reported range and the owner's maximum;
 *  - on the supplement write channel, exactly: the unlock frame for this treadmill's name, and manual mode.
 * No setting, incline, reset or any other opcode can pass.
 */
object GattPolicy {
    val ENABLE_NOTIFICATION: ByteArray = byteArrayOf(0x01, 0x00)
    val ENABLE_INDICATION: ByteArray = byteArrayOf(0x02, 0x00)

    fun isDescriptorWriteAllowed(characteristic: UUID, descriptor: UUID, value: ByteArray, control: Boolean = false): Boolean {
        if (descriptor != Ftms.CCCD) return false
        if (characteristic == Ftms.TREADMILL_DATA) return value.contentEquals(ENABLE_NOTIFICATION)
        if (!control) return false
        return when (characteristic) {
            Ftms.MACHINE_STATUS, Ftms.SUPPLEMENT_NOTIFY -> value.contentEquals(ENABLE_NOTIFICATION)
            Ftms.CONTROL_POINT -> value.contentEquals(ENABLE_INDICATION)
            else -> false
        }
    }

    fun checkDescriptorWrite(characteristic: UUID, descriptor: UUID, value: ByteArray, control: Boolean = false) {
        if (!isDescriptorWriteAllowed(characteristic, descriptor, value, control)) {
            throw SecurityException("Blocked write to $characteristic/$descriptor")
        }
    }

    /** The limits a speed command must fall inside: the treadmill's reported range, capped by the owner's maximum. */
    data class Limits(val bleName: String, val minKmh: Double, val maxKmh: Double)

    /** [limits] is null when control is off or the speed range is unknown: then nothing is allowed. */
    fun isCharacteristicWriteAllowed(characteristic: UUID, value: ByteArray, limits: Limits?): Boolean {
        if (limits == null) return false
        return when (characteristic) {
            Ftms.CONTROL_POINT -> when {
                value.contentEquals(BeltCommands.REQUEST_CONTROL) || value.contentEquals(BeltCommands.START) ||
                    value.contentEquals(BeltCommands.STOP) || value.contentEquals(BeltCommands.PAUSE) -> true
                else -> BeltCommands.speedOf(value)?.let { it >= limits.minKmh - 1e-9 && it <= limits.maxKmh + 1e-9 } ?: false
            }
            Ftms.SUPPLEMENT_WRITE -> value.contentEquals(BeltCommands.MANUAL_MODE) ||
                (value.size == 9 && value.contentEquals(BeltCommands.unlock(limits.bleName, value[3].toInt() and 0xFF)))
            else -> false
        }
    }

    fun checkCharacteristicWrite(characteristic: UUID, value: ByteArray, limits: Limits?) {
        if (!isCharacteristicWriteAllowed(characteristic, value, limits)) {
            throw SecurityException("Blocked command to $characteristic")
        }
    }
}
