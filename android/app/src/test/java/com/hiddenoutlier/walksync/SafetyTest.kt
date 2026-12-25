package com.hiddenoutlier.walksync

import com.hiddenoutlier.walksync.core.Ftms
import com.hiddenoutlier.walksync.core.GattPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Proof that belt-control commands cannot be sent. */
class SafetyTest {
    private val mainSrc = File("src/main/java")

    @Test fun onlyTheNotificationSubscribeIsAllowed() {
        assertTrue(GattPolicy.isDescriptorWriteAllowed(Ftms.TREADMILL_DATA, Ftms.CCCD, byteArrayOf(1, 0)))
        // Anything else: other values (indications, disable), other characteristics, other descriptors.
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.TREADMILL_DATA, Ftms.CCCD, byteArrayOf(2, 0)))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.TREADMILL_DATA, Ftms.CCCD, byteArrayOf(0, 0)))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.CONTROL_POINT, Ftms.CCCD, byteArrayOf(1, 0)))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.CONTROL_POINT, Ftms.CCCD, byteArrayOf(2, 0)))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.TREADMILL_DATA, UUID.randomUUID(), byteArrayOf(1, 0)))
    }

    @Test fun controlPointCommandsAreRefused() {
        // FTMS opcodes: 0x00 request control, 0x02 set speed, 0x07 start/resume, 0x08 stop/pause.
        for (cmd in listOf(byteArrayOf(0x00), byteArrayOf(0x02, 0x2c, 0x01), byteArrayOf(0x07), byteArrayOf(0x08, 0x01))) {
            assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, cmd))
        }
        try {
            GattPolicy.checkDescriptorWrite(Ftms.CONTROL_POINT, Ftms.CCCD, byteArrayOf(2, 0))
            throw AssertionError("not blocked")
        } catch (_: SecurityException) {}
    }

    @Test fun noCodeWritesACharacteristicOrUsesTheControlPoint() {
        val kotlin = mainSrc.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(kotlin.size > 5)
        for (f in kotlin) {
            val code = f.readLines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
            assertFalse("${f.name} writes a characteristic",
                Regex("writeCharacteristic|ReliableWrite").containsMatchIn(code))
            // The Control Point UUID is defined (for the tests) but no app code may refer to it.
            if (f.name != "Ftms.kt") assertFalse("${f.name} uses the control point", "CONTROL_POINT" in code)
        }
    }

    @Test fun everyDescriptorWriteIsCheckedByThePolicy() {
        val kotlin = mainSrc.walkTopDown().filter { it.extension == "kt" }
        for (f in kotlin) {
            val text = f.readText()
            if ("writeDescriptor(" in text) {
                assertTrue("${f.name} writes a descriptor without GattPolicy", "GattPolicy.checkDescriptorWrite(" in text)
                assertEquals("only TreadmillLink may write descriptors", "TreadmillLink.kt", f.name)
            }
        }
    }

    @Test fun manifestHasNoInternetPermission() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("android.permission.INTERNET"))
        assertFalse(manifest.contains("READ_STEPS") || manifest.contains("health.READ_"))
    }
}
