package com.github.damontecres.wholphin.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TrueHdMatPackerTest {
    private fun unit(
        time: Int,
        sync: Boolean,
    ): ByteBuffer =
        ByteBuffer.allocateDirect(12).apply {
            putShort(0, 6)
            putShort(2, time.toShort())
            if (sync) putInt(4, 0xf8726fba.toInt())
            putShort(10, 0x1234)
        }

    @Test
    fun seekSkipsUnitsUntilMajorSyncAndFinishesTheLastBurstOnce() {
        val packer = TrueHdMatPacker()
        assertNull(packer.pack(unit(0, false), 12))
        assertNull(packer.finish())
        assertNull(packer.pack(unit(40, true), 12))
        val tail = checkNotNull(packer.finish())
        assertEquals(61440, tail.remaining())
        assertEquals(0x1234, tail.order(ByteOrder.LITTLE_ENDIAN).getShort(8 + 20 + 10).toInt())
        assertEquals(0, tail.get(500).toInt())
        assertNull(packer.finish())
    }

    @Test
    fun timestampWrapKeepsTheSameCarrierAndPreservesTheHeader() {
        fun burst(start: Int): ByteArray {
            val packer = TrueHdMatPacker()
            for (n in 0..24) {
                val input = unit(start + n * 40, n == 0)
                val ready = packer.pack(input, 12) ?: continue
                assertEquals(24, n)
                return ByteArray(ready.remaining()).also { ready.get(it) }
            }
            error("Expected a full burst")
        }
        val plain = burst(0)
        val wrapped = burst(65520)
        val header = byteArrayOf(0x72, 0xf8.toByte(), 0x1f, 0x4e, 0x16, 0, 0xf0.toByte(), 0xef.toByte())
        assertArrayEquals(header, plain.copyOf(8))
        // Input timestamps differ, but the timing offset of every access unit must be identical.
        for (n in 0..23) {
            val offset = 8 + if (n == 0) 20 else n * 2560
            assertEquals(0x34.toByte(), plain[offset + 10])
            assertEquals(plain[offset + 10], wrapped[offset + 10])
        }
    }
}
