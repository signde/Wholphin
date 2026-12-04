// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FFmpeg libavformat/spdifenc.c.
// Copyright (c) 2009 Bartlomiej Wolowiec, 2010/2020 Anssi Hannula, 2010 Carl Eugen Hoyos.
package com.github.damontecres.wholphin.util

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Packs TrueHD access units into 20 ms IEC 61937 bursts for an eight-channel HDMI carrier. */
internal class TrueHdMatPacker {
    companion object {
        const val BURST_BYTES = 61440
        private const val PAYLOAD_BYTES = 61424
        private val markers =
            listOf(
                0 to "079e000384010101800056a53bf48183498077e0",
                30708 to "c3c142493bfa8283498077e0",
                61408 to "c3c2c0c4000000000000000000009711",
            ).map { (offset, hex) -> offset to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
    }

    private val payload = ByteBuffer.allocate(PAYLOAD_BYTES) // MAT payload is big endian.
    private val words = payload.asShortBuffer()
    private val burst = ByteBuffer.allocateDirect(BURST_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private val outputWords =
        burst
            .duplicate()
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply { position(8) }
            .asShortBuffer()
    private var hasAudio = false
    private var marker = 0
    private var samplesPerUnit = 0
    private var previousSize = 0
    private var previousTime = 0

    init {
        burst.putShort(0, 0xf872.toShort())
        burst.putShort(2, 0x4e1f)
        burst.putShort(4, 0x16)
        burst.putShort(6, PAYLOAD_BYTES.toShort())
    }

    /** Consumes one whole access unit. Drain a returned burst before reading the next unit. */
    fun pack(
        input: ByteBuffer,
        size: Int,
    ): ByteBuffer? {
        val start = input.position()
        val end = start + size
        if (size >= 10 && input.get(start + 4) == 0xf8.toByte() && input.get(start + 5) == 0x72.toByte() &&
            input.get(start + 6) == 0x6f.toByte() && input.get(start + 7) == 0xba.toByte()
        ) {
            samplesPerUnit = 40 shl ((input.get(start + 8).toInt() ushr 4) and 3)
        }
        if (samplesPerUnit == 0) {
            input.position(end) // Seek may land before the first major sync.
            return null
        }
        val timing = ((input.get(start + 2).toInt() and 255) shl 8) or (input.get(start + 3).toInt() and 255)
        val delta = ((timing - previousTime) and 65535) * 2560 / samplesPerUnit - previousSize
        var padding = if (previousSize != 0 && delta in 0 until PAYLOAD_BYTES / 2) delta else 0
        var accounted = size
        var ready = false
        while (input.position() < end || padding > 0 || payload.position() == markers[marker].first) {
            if (payload.position() == markers[marker].first) {
                val bytes = markers[marker].second
                payload.put(bytes)
                var overhead = bytes.size
                marker++
                if (marker == markers.size) {
                    completeBurst()
                    ready = true
                    overhead += BURST_BYTES - PAYLOAD_BYTES
                }
                val covered = minOf(overhead, padding)
                accounted += overhead - covered
                padding -= covered
            }
            val free = markers[marker].first - payload.position()
            if (padding > 0) {
                val count = minOf(free, padding)
                java.util.Arrays.fill(payload.array(), payload.position(), payload.position() + count, 0.toByte())
                payload.position(payload.position() + count)
                padding -= count
            } else if (input.position() < end) {
                val count = minOf(free, end - input.position())
                input.get(payload.array(), payload.position(), count)
                if (count > 0) hasAudio = true
                payload.position(payload.position() + count)
            }
        }
        previousTime = timing
        previousSize = accounted
        return if (ready) burst else null
    }

    /** Deliver the final access units even when they occupy less than one carrier burst. */
    fun finish(): ByteBuffer? {
        if (!hasAudio) return null
        while (marker < markers.size) {
            val (offset, code) = markers[marker++]
            java.util.Arrays.fill(payload.array(), payload.position(), offset, 0.toByte())
            payload.position(offset)
            payload.put(code)
        }
        completeBurst()
        return burst
    }

    private fun completeBurst() {
        outputWords.clear()
        words.rewind()
        outputWords.put(words)
        burst.clear()
        marker = 0
        payload.clear()
        hasAudio = false
    }
}
