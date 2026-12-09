// SPDX-License-Identifier: GPL-2.0-or-later
package com.github.damontecres.wholphin.util.omniphony

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One session of the Omniphony add-on ([OmniphonyAddon]): one of its helper programs, reached through two pipes in
 * the add-on's messages. A request is an op (one byte), its payload's length (u32) and the payload; each gets a reply,
 * a status (i32: 0 OK, <0 failed), its payload's length (u32) and the payload; little-endian, strings as their length
 * (u32) and UTF-8 bytes. Used from one thread at a time. When the helper ends without being asked (it crashed, or
 * Android ended the add-on), [lost] is true and every call fails.
 */
class OmniphonySession internal constructor(
    private val toHelper: OutputStream,
    fromHelper: InputStream,
) : Closeable {
    private val fromHelper = DataInputStream(BufferedInputStream(fromHelper, BUFFER_BYTES))

    /** The output's channels (2: the render is binaural). */
    var channelCount = 0
        private set

    @Volatile
    var lost = false
        private set
    private var closed = false

    private var request = ByteArray(INITIAL_BYTES)
    private var reply = ByteArray(INITIAL_BYTES)
    private val replyHead = ByteArray(REPLY_HEAD_BYTES)
    private var status = 0
    private var replyBytes = 0

    // A packet's audio the caller's output had no room for: handed over when it asks again, with the same packet and a
    // bigger output
    private var held = false
    private var heldFrames = 0
    private var heldPtsUs = 0L

    /** 0 when applied, <0 when the engine refuses the key or value (or the helper has ended). */
    @Synchronized
    fun setOption(
        key: String,
        value: String,
    ): Int {
        val keyBytes = key.toByteArray()
        val valueBytes = value.toByteArray()
        val sent =
            call(OP_SET_OPTION, 2 * Int.SIZE_BYTES + keyBytes.size + valueBytes.size) {
                it.putString(keyBytes)
                it.putString(valueBytes)
            }
        return if (sent) status else LOST
    }

    /** The engine's own delay, in samples; 0 when the helper does not say. */
    @Synchronized
    fun latencySamples(): Long = if (call(OP_LATENCY) && status == 0 && replyBytes >= Long.SIZE_BYTES) replyFields().long else 0L

    @Synchronized
    fun reset() {
        held = false
        call(OP_RESET)
    }

    /** What the session renders: "format, N objects, HRIR model, latency N samples"; null when the helper does not say. */
    @Synchronized
    fun describe(): String? = if (call(OP_DESCRIBE) && status == 0) String(reply, 0, replyBytes, Charsets.UTF_8) else null

    /**
     * Renders [length] bytes of [input] from [offset] into [output] (floats, the output's channels interleaved, from its
     * start). [result] gets the frames written and the pts of the packet the audio came from. Returns 0 (OK, maybe no
     * frames yet), >0 when [output] is too small (call again with the same input and a bigger one: the audio is kept),
     * <0 on an error ([LOST] when the helper has ended).
     */
    @Synchronized
    @Suppress("LongParameterList") // One call per packet, as the decoder and the sink hold their buffers
    fun process(
        input: ByteBuffer,
        offset: Int,
        length: Int,
        ptsUs: Long,
        output: ByteBuffer,
        result: LongArray,
    ): Int {
        if (!held) {
            val sent =
                call(OP_PROCESS, Long.SIZE_BYTES + length) {
                    it.putLong(ptsUs)
                    val packet = input.duplicate()
                    packet.limit(offset + length)
                    packet.position(offset)
                    it.put(packet)
                }
            if (!sent) return LOST
            if (status != 0) return status
            val fields = replyFields()
            heldFrames = fields.int
            heldPtsUs = fields.long
            if (heldFrames < 0 || replyBytes != PROCESS_FIELDS + heldFrames * channelCount * Float.SIZE_BYTES) {
                Timber.w("Omniphony: a reply of %d bytes for %d frames", replyBytes, heldFrames)
                return BAD_REPLY
            }
            held = true
        }
        val bytes = heldFrames * channelCount * Float.SIZE_BYTES
        if (output.capacity() < bytes) return 1
        val target = output.duplicate()
        target.clear()
        target.put(reply, PROCESS_FIELDS, bytes)
        held = false
        result[0] = heldFrames.toLong()
        result[1] = heldPtsUs
        return 0
    }

    /** Ends the session and its helper. */
    @Synchronized
    override fun close() {
        if (closed) return
        if (!lost) call(OP_CLOSE)
        closed = true
        try {
            toHelper.close()
        } catch (_: IOException) {
        }
        try {
            fromHelper.close()
        } catch (_: IOException) {
        }
    }

    /** Sends [op] with the payload [write] puts after its head, and reads the reply; false when the helper has ended. */
    private inline fun call(
        op: Int,
        payloadBytes: Int = 0,
        write: (ByteBuffer) -> Unit = {},
    ): Boolean {
        if (lost || closed) return false
        val size = REQUEST_HEAD_BYTES + payloadBytes
        if (request.size < size) request = ByteArray(size + size / 2)
        val buffer = ByteBuffer.wrap(request, 0, size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(op.toByte())
        buffer.putInt(payloadBytes)
        write(buffer)
        return try {
            toHelper.write(request, 0, size)
            toHelper.flush()
            fromHelper.readFully(replyHead)
            val head = ByteBuffer.wrap(replyHead).order(ByteOrder.LITTLE_ENDIAN)
            status = head.int
            replyBytes = head.int
            if (replyBytes !in 0..MAX_REPLY_BYTES) throw IOException("a reply of $replyBytes bytes")
            if (reply.size < replyBytes) reply = ByteArray(replyBytes + replyBytes / 2)
            fromHelper.readFully(reply, 0, replyBytes)
            true
        } catch (e: IOException) {
            lost = true
            Timber.w("Omniphony: the add-on's helper ended (%s)", e.message)
            false
        }
    }

    private fun replyFields(): ByteBuffer = ByteBuffer.wrap(reply, 0, replyBytes).order(ByteOrder.LITTLE_ENDIAN)

    companion object {
        /** A call to a helper that has ended. */
        const val LOST = -200
        private const val BAD_REPLY = -201

        private const val OP_OPEN = 1
        private const val OP_SET_OPTION = 2
        private const val OP_PROCESS = 3
        private const val OP_RESET = 4
        private const val OP_LATENCY = 5
        private const val OP_DESCRIBE = 6
        private const val OP_CLOSE = 7

        private const val REQUEST_HEAD_BYTES = 5
        private const val REPLY_HEAD_BYTES = 8

        // A rendered packet's reply: frames (u32) and pts (i64), then the audio
        private const val PROCESS_FIELDS = 12
        private const val INITIAL_BYTES = 64 * 1024
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_REPLY_BYTES = 64 * 1024 * 1024

        /**
         * Opens [codec] at [sampleRate] with the engine's [config] (YAML) in the helper behind [toHelper] and
         * [fromHelper]; null (and the helper ended) when the session does not start.
         */
        internal fun open(
            toHelper: OutputStream,
            fromHelper: InputStream,
            codec: String,
            sampleRate: Int,
            config: String,
        ): OmniphonySession? {
            val session = OmniphonySession(toHelper, fromHelper)
            val codecBytes = codec.toByteArray()
            val configBytes = config.toByteArray()
            val sent =
                session.call(OP_OPEN, 3 * Int.SIZE_BYTES + codecBytes.size + configBytes.size) {
                    it.putInt(sampleRate)
                    it.putString(codecBytes)
                    it.putString(configBytes)
                }
            if (!sent || session.status != 0 || session.replyBytes < Int.SIZE_BYTES) {
                Timber.w("Omniphony: no %s session at %d Hz (%d)", codec, sampleRate, session.status)
                session.close()
                return null
            }
            session.channelCount = session.replyFields().int
            return session
        }
    }
}

/** A string of the messages: its length, then its bytes. */
private fun ByteBuffer.putString(bytes: ByteArray) {
    putInt(bytes.size)
    put(bytes)
}
