package com.hiddenoutlier.walksync.core

import java.util.UUID

/**
 * The only writes this app may ever send to the treadmill. Version 1 is read-only: it never starts or stops the belt
 * or changes its speed or settings.
 *
 * Allowed: one write per connection to the Treadmill Data characteristic's CCCD descriptor with the standard
 * "enable notifications" value (01 00). This asks the treadmill to send its live data; it changes nothing on the
 * machine. The write may be repeated if no data arrives (some KingSmith firmware ignores the first one).
 *
 * Everything else, including every write to a characteristic (the FTMS Control Point is how belt commands are sent),
 * is refused. The BLE code calls [checkDescriptorWrite] before writing and has no code path that writes a
 * characteristic; a unit test checks the source for that.
 */
object GattPolicy {
    val ENABLE_NOTIFICATION: ByteArray = byteArrayOf(0x01, 0x00)
    val NOTIFY_ALLOWED: Set<UUID> = setOf(Ftms.TREADMILL_DATA)

    fun isDescriptorWriteAllowed(characteristic: UUID, descriptor: UUID, value: ByteArray): Boolean =
        characteristic in NOTIFY_ALLOWED && descriptor == Ftms.CCCD && value.contentEquals(ENABLE_NOTIFICATION)

    fun checkDescriptorWrite(characteristic: UUID, descriptor: UUID, value: ByteArray) {
        if (!isDescriptorWriteAllowed(characteristic, descriptor, value)) {
            throw SecurityException("Blocked write to $characteristic/$descriptor: the app is read-only")
        }
    }

    /** Characteristic writes are never allowed in version 1. */
    @Suppress("UNUSED_PARAMETER")
    fun isCharacteristicWriteAllowed(characteristic: UUID, value: ByteArray): Boolean = false
}
