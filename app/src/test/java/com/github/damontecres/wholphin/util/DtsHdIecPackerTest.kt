package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DtsHdIecPackerTest {
    private fun accessUnit(size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(size + 3)
        buffer.position(3)
        buffer.putInt(0x7ffe8001)
        buffer.putShort(0xfc3c.toShort()) // 16 core blocks, or 512 samples
        buffer.putShort(0)
        buffer.put(0x34) // 48 kHz
        while (buffer.hasRemaining()) buffer.put(0x5a)
        buffer.position(3)
        return buffer.order(ByteOrder.nativeOrder())
    }

    @Test
    fun preservesTheExtensionAndPadsAnOddLengthUnit() {
        val packer = DtsHdIecPacker()
        packer.pack(accessUnit(1024)) // Exercise reuse with a shorter second unit.
        val input = accessUnit(101)
        val burst = checkNotNull(packer.pack(input))
        assertEquals(3, input.position())
        assertEquals(32768, burst.remaining())
        assertEquals(0x0411, burst.getShort(4).toInt())
        assertEquals(120, burst.getShort(6).toInt())
        assertEquals(101, burst.getShort(18).toInt())
        assertEquals(0x7ffe, burst.getShort(20).toInt())
        assertEquals(0x5a00, burst.getShort(120).toInt())
        for (i in 122 until burst.limit()) assertEquals(0, burst.get(i).toInt())
    }

    @Test
    fun rejectsAnOversizeUnitWithoutStrippingItsExtension() {
        val input = accessUnit(32768)
        assertNull(DtsHdIecPacker().pack(input))
        assertEquals(3, input.position())
    }

    @Test
    fun rejectsNonCoreSyncAndIncompleteHeaders() {
        val input = accessUnit(64)
        input.put(input.position(), 0x64)
        assertEquals(0, DtsHdIecPacker.coreRate(input))
        assertNull(DtsHdIecPacker().pack(ByteBuffer.allocate(5)))
    }
}
