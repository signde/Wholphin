// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FFmpeg libavformat/spdifenc.c.
// Copyright (c) 2009 Bartlomiej Wolowiec, 2010/2020 Anssi Hannula, 2010 Carl Eugen Hoyos.
package com.github.damontecres.wholphin.util

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One complete core + HD access unit per IEC 61937 type IV burst. Media3 does not batch DTS. */
internal class DtsHdIecPacker {
    companion object {
        private const val CORE_SYNC = 0x7ffe8001
        private const val MAX_PERIOD = 16384
        private val zeroes = ByteArray(MAX_PERIOD * 4)
        private val startCode = byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0, -2, -2) // little-endian carrier words

        fun coreRate(input: ByteBuffer): Int {
            if (input.remaining() < 10) return 0
            val header = input.duplicate().order(ByteOrder.BIG_ENDIAN)
            val pos = header.position()
            if (header.getInt(pos) != CORE_SYNC) return 0
            return when ((header[pos + 8].toInt() ushr 2) and 15) {
                13 -> 48000
                8 -> 44100
                else -> 0
            }
        }
    }

    private val burst = ByteBuffer.allocateDirect(MAX_PERIOD * 4).order(ByteOrder.LITTLE_ENDIAN)

    /** Leaves the input position untouched until the caller has delivered the entire burst. */
    fun pack(input: ByteBuffer): ByteBuffer? {
        if (coreRate(input) == 0) return null
        val data = input.duplicate().order(ByteOrder.BIG_ENDIAN)
        val blocks = ((data.getShort(data.position() + 4).toInt() ushr 2) and 127) + 1
        // Eight 16-bit channels at four times the core rate = 16 IEC stereo frames per sample.
        val period = blocks * 32 * 16
        if (period !in 512..MAX_PERIOD || Integer.bitCount(period) != 1) return null
        val bytes = data.remaining()
        val payloadSize = startCode.size + 2 + bytes
        val lengthCode = ((payloadSize + 23) and -16) - 8
        if (lengthCode > 65535 || lengthCode > period * 4 - 8) return null

        burst.clear()
        burst.limit(period * 4)
        burst.putShort(0xf872.toShort())
        burst.putShort(0x4e1f)
        burst.putShort((0x11 or (Integer.numberOfTrailingZeros(period / 512) shl 8)).toShort())
        burst.putShort(lengthCode.toShort())
        burst.put(startCode)
        burst.putShort(bytes.toShort())
        while (data.remaining() >= 2) burst.putShort(data.short)
        if (data.hasRemaining()) burst.putShort((data.get().toInt() shl 8).toShort())
        burst.put(zeroes, 0, burst.remaining())
        burst.flip()
        return burst
    }
}
