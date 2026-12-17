package com.parampilot.auto

import org.junit.Assert.*
import org.junit.Test

class BleRecoveryTest {
    @Test fun packetsFitAttValueAtAnyMtu() {
        val frame = ByteArray(2000) { (it % 251).toByte() }
        for (mtu in listOf(23, 100, 185, 247, 512, 517)) {
            val packets = GalaxyBle.packets(frame, mtu)
            assertTrue("mtu=$mtu", packets.all { it.size <= mtu - 3 })
            val assembler = GalaxyBle.FrameAssembler()
            var out: ByteArray? = null
            // FrameAssembler expects length-prefixed frame; wrap it.
            val wrapped = GalaxyBle.uint32be(frame.size) + frame
            for (p in GalaxyBle.packets(wrapped, mtu)) {
                assembler.append(p)?.let { out = it }
            }
            assertArrayEquals("mtu=$mtu", frame, out)
        }
    }

    @Test fun writeTypeFromProperties() {
        assertEquals(BleRecovery.WRITE_TYPE_DEFAULT,
            BleRecovery.writeTypeFor(BleRecovery.PROPERTY_WRITE))
        assertEquals(BleRecovery.WRITE_TYPE_NO_RESPONSE,
            BleRecovery.writeTypeFor(BleRecovery.PROPERTY_WRITE_NO_RESPONSE))
        assertEquals(BleRecovery.WRITE_TYPE_DEFAULT,
            BleRecovery.writeTypeFor(
                BleRecovery.PROPERTY_WRITE or BleRecovery.PROPERTY_WRITE_NO_RESPONSE))
    }

    @Test fun retryOnlyWhenSafe() {
        val writeStart = "Bluetooth write failed to start (code=201 size=247 mtu=247)"
        assertTrue(BleRecovery.isRecoverable(writeStart))
        // Nothing reached the comma: any method may retry.
        assertTrue(BleRecovery.shouldRetry("POST", writeStart, packetsWritten = 0, attempt = 0))
        // Frame fully written, response lost: POST must not duplicate.
        assertFalse(BleRecovery.shouldRetry("POST", "Bluetooth response timed out on TX", 3, 0))
        assertTrue(BleRecovery.shouldRetry("GET", "Bluetooth response timed out on TX", 3, 0))
        // Only one retry; non-recoverable never retries.
        assertFalse(BleRecovery.shouldRetry("GET", writeStart, 0, attempt = 1))
        assertFalse(BleRecovery.shouldRetry("GET", "Response id mismatch", 0, 0))
        // POST write timeout may have transmitted: no retry.
        assertFalse(BleRecovery.shouldRetry("POST", "Bluetooth write timed out", 0, 0))
        assertTrue(BleRecovery.isRecoverable("Bluetooth request exceeded its total deadline"))
        assertTrue(BleRecovery.isRecoverable("Timed out connecting to the Galaxy bridge"))
        assertFalse(BleRecovery.isRecoverable(null))
        assertEquals(BleRecovery.WRITE_TYPE_DEFAULT, BleRecovery.writeTypeFor(0))
        assertEquals(500L, BleRecovery.backoffMs(0))
    }
}
