package com.hiddenoutlier.walksync

import com.hiddenoutlier.walksync.core.BeltCommands
import com.hiddenoutlier.walksync.core.Ftms
import com.hiddenoutlier.walksync.core.GattPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.random.Random

internal fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
internal fun String.hexToBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** Proof that only the approved belt commands can be sent, and only with control switched on. */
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

    private val limits = GattPolicy.Limits("KS-EW-ZC3", 1.6, 6.4)

    @Test fun controlChannelsNeedControlSwitchedOn() {
        for (ch in listOf(Ftms.MACHINE_STATUS, Ftms.SUPPLEMENT_NOTIFY)) {
            assertFalse(GattPolicy.isDescriptorWriteAllowed(ch, Ftms.CCCD, byteArrayOf(1, 0)))
            assertTrue(GattPolicy.isDescriptorWriteAllowed(ch, Ftms.CCCD, byteArrayOf(1, 0), control = true))
        }
        assertTrue(GattPolicy.isDescriptorWriteAllowed(Ftms.CONTROL_POINT, Ftms.CCCD, byteArrayOf(2, 0), control = true))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.CONTROL_POINT, Ftms.CCCD, byteArrayOf(0, 0), control = true))
        assertFalse(GattPolicy.isDescriptorWriteAllowed(Ftms.SPEED_RANGE, Ftms.CCCD, byteArrayOf(1, 0), control = true))
    }

    @Test fun commandsAreRefusedWhenControlIsOff() {
        for (cmd in listOf(byteArrayOf(0x00), byteArrayOf(0x02, 0x40, 0x01), byteArrayOf(0x07), byteArrayOf(0x08, 0x01))) {
            assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, cmd, null))
        }
        try {
            GattPolicy.checkCharacteristicWrite(Ftms.CONTROL_POINT, byteArrayOf(0x07), null)
            throw AssertionError("not blocked")
        } catch (_: SecurityException) {}
    }

    @Test fun onlyTheApprovedCommandsPass() {
        val ok = listOf(byteArrayOf(0x00), byteArrayOf(0x07), byteArrayOf(0x08, 0x01), byteArrayOf(0x08, 0x02),
            BeltCommands.setSpeed(1.6), BeltCommands.setSpeed(3.2), BeltCommands.setSpeed(6.4))
        for (c in ok) assertTrue(c.toHex(), GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, c, limits))
        val bad = listOf(BeltCommands.setSpeed(6.5), BeltCommands.setSpeed(1.5), BeltCommands.setSpeed(0.0),
            byteArrayOf(0x01), byteArrayOf(0x03, 0, 0), byteArrayOf(0x08, 0x03), byteArrayOf(0x07, 0x00), byteArrayOf(0x02, 0x40),
            byteArrayOf(0x02, 0x40, 0x01, 0x00), byteArrayOf(), byteArrayOf(0x10, 0x01), byteArrayOf(0x0e))
        for (c in bad) assertFalse(c.toHex(), GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, c, limits))
        // The owner's lower maximum is enforced by the policy too.
        assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, BeltCommands.setSpeed(4.0), limits.copy(maxKmh = 3.9)))
        // Commands to any other characteristic are refused.
        assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.TREADMILL_DATA, byteArrayOf(0x07), limits))
        assertFalse(GattPolicy.isCharacteristicWriteAllowed(UUID.randomUUID(), byteArrayOf(0x07), limits))
    }

    @Test fun supplementAllowsOnlyUnlockAndManualMode() {
        assertTrue(GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, BeltCommands.MANUAL_MODE, limits))
        // The unlock frame KS Fit sent, from the capture.
        val captured = "710005a6d35a4333bf".hexToBytes()
        assertTrue(BeltCommands.unlock("KS-EW-ZC3", 0xa6)!!.contentEquals(captured))
        assertTrue(GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, captured, limits))
        val bad = listOf("7200000072", "7101088ae12d6bd07b64002c", "7501010278", "75010101", "710005a6d35a4334bf",
            "710005a6d35a4333be", "7201030778007d", "")
        for (h in bad) assertFalse(h, GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, h.hexToBytes(), limits))
        assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, captured, limits.copy(bleName = "KS-HD-Z1D")))
        assertFalse(GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, captured, null))
    }

    @Test fun fuzzedFramesNeverPassUnlessApproved() {
        val rnd = Random(42)
        val approvedCp = setOf("00", "07", "0801", "0802")
        repeat(200_000) {
            val b = ByteArray(rnd.nextInt(0, 10)) { rnd.nextInt(256).toByte() }
            if (GattPolicy.isCharacteristicWriteAllowed(Ftms.CONTROL_POINT, b, limits)) {
                val speed = BeltCommands.speedOf(b)
                assertTrue(b.toHex(), b.toHex() in approvedCp || (speed != null && speed in 1.6..6.4))
            }
            if (GattPolicy.isCharacteristicWriteAllowed(Ftms.SUPPLEMENT_WRITE, b, limits)) {
                assertTrue(b.toHex(), b.contentEquals(BeltCommands.MANUAL_MODE) || b.contentEquals(BeltCommands.unlock("KS-EW-ZC3", b[3].toInt() and 0xFF)))
            }
        }
    }

    @Test fun onlyTheLinkWritesAndEveryWriteIsChecked() {
        val kotlin = mainSrc.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(kotlin.size > 5)
        for (f in kotlin) {
            val code = f.readLines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
            assertFalse("${f.name} uses a reliable write", "ReliableWrite" in code)
            if (Regex("""\.writeCharacteristic\(""").containsMatchIn(code)) {
                assertEquals("only TreadmillLink may write characteristics", "TreadmillLink.kt", f.name)
                assertEquals("each characteristic write needs its own policy check",
                    Regex("""\.writeCharacteristic\(""").findAll(code).count(), 2) // API 33+ and older overloads
                assertTrue("GattPolicy.checkCharacteristicWrite(" in code)
            }
            if ("CONTROL_POINT" in code) assertTrue("${f.name} uses the control point",
                f.name in setOf("Ftms.kt", "GattPolicy.kt", "TreadmillLink.kt", "BeltController.kt"))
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

    @Test fun controlIsOffByDefault() {
        val prefs = File("src/main/java/com/hiddenoutlier/walksync/data/Prefs.kt").readText()
        assertTrue(prefs.contains("""getBoolean("belt_control", false)"""))
    }

    @Test fun manifestHasNoInternetPermission() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("android.permission.INTERNET"))
        assertFalse(manifest.contains("READ_STEPS") || manifest.contains("health.READ_"))
    }
}
