// SPDX-License-Identifier: GPL-2.0-or-later
package com.github.damontecres.wholphin.util.omniphony

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/** The session's side of the add-on's messages, against a helper that answers as the add-on's does. */
class OmniphonySessionTest {
    @Test
    fun opensRendersAndCloses() {
        val helper = FakeHelper().apply { start() }
        val session = checkNotNull(open(helper))
        assertEquals(2, session.channelCount)
        assertEquals(Triple(48_000, "pcm", "render: {}"), helper.opened)

        val packet = ByteBuffer.allocateDirect(64)
        packet.position(16) // the packet is 16 bytes from here: 4 frames, as the fake helper renders it
        val output = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
        val result = LongArray(2)
        assertEquals(0, session.process(packet, 16, 16, 100_000, output, result))
        assertEquals(4L, result[0])
        assertEquals(99_000L, result[1]) // the pts of the packet the audio came from
        assertArrayEquals(FloatArray(8) { it.toFloat() }, FloatArray(8) { output.getFloat(it * Float.SIZE_BYTES) }, 0f)

        assertEquals(-1, session.setOption("no_such_option", "1"))
        assertEquals(0, session.setOption("decode_thread", "on"))
        assertEquals(480L, session.latencySamples())
        assertEquals("unnamed, 0 objects, HRIR saf, latency 480 samples", session.describe())
        session.close()
        helper.join(JOIN_MS)
        assertEquals(listOf(OPEN, PROCESS, SET_OPTION, SET_OPTION, LATENCY, DESCRIBE, CLOSE), helper.ops)
        assertFalse(session.lost)
    }

    /** An output too small for the audio gets it on the call again, without the packet going to the helper twice */
    @Test
    fun keepsTheAudioForABiggerOutput() {
        val helper = FakeHelper().apply { start() }
        val session = checkNotNull(open(helper))
        val packet = ByteBuffer.allocateDirect(400)
        val result = LongArray(2)
        assertTrue(session.process(packet, 0, 400, 0, ByteBuffer.allocateDirect(16), result) > 0)
        val output = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
        assertEquals(0, session.process(packet, 0, 400, 0, output, result))
        assertEquals(100L, result[0])
        assertEquals(199f, output.getFloat(199 * Float.SIZE_BYTES))
        session.close()
        helper.join(JOIN_MS)
        assertEquals(listOf(OPEN, PROCESS, CLOSE), helper.ops)
    }

    @Test
    fun aHelperThatEndsIsLost() {
        val helper = FakeHelper(answers = 1).apply { start() }
        val session = checkNotNull(open(helper))
        val result = LongArray(2)
        val status = session.process(ByteBuffer.allocateDirect(16), 0, 16, 0, ByteBuffer.allocateDirect(64), result)
        assertEquals(OmniphonySession.LOST, status)
        assertTrue(session.lost)
        assertEquals(OmniphonySession.LOST, session.setOption("decode_thread", "on"))
        session.close()
        helper.join(JOIN_MS)
    }

    @Test
    fun aSessionThatDoesNotStartIsNull() {
        val helper = FakeHelper(refuseOpen = true).apply { start() }
        assertEquals(null, open(helper))
        helper.join(JOIN_MS)
        assertEquals(listOf(OPEN, CLOSE), helper.ops)
    }

    private fun open(helper: FakeHelper) = OmniphonySession.open(helper.sessionOut, helper.sessionIn, "pcm", 48_000, "render: {}")

    /**
     * Answers as the add-on's helper does: a PROCESS packet of n bytes renders n / 4 stereo frames, numbered from 0,
     * from the packet 1 ms before; it ends (closes its end) after [answers] replies.
     */
    private class FakeHelper(
        private val answers: Int = Int.MAX_VALUE,
        private val refuseOpen: Boolean = false,
    ) : Thread() {
        private val toSession = PipedOutputStream()
        private val fromSession = PipedInputStream(PIPE_BYTES)
        val sessionIn = PipedInputStream(toSession, PIPE_BYTES)
        val sessionOut = PipedOutputStream(fromSession)
        val ops = CopyOnWriteArrayList<Int>()

        @Volatile
        var opened: Triple<Int, String, String>? = null

        override fun run() {
            val input = DataInputStream(fromSession)
            try {
                while (true) {
                    val op = input.read()
                    if (op < 0) return
                    val payload = ByteArray(Integer.reverseBytes(input.readInt())).also { input.readFully(it) }
                    ops += op
                    if (ops.size > answers) {
                        toSession.close()
                        return
                    }
                    val request = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                    when (op) {
                        OPEN -> {
                            opened = Triple(request.int, request.string(), request.string())
                            if (refuseOpen) reply(-1) else reply(0, fields(4) { putInt(2) })
                        }

                        SET_OPTION -> {
                            reply(if (request.string() == "decode_thread") 0 else -1)
                        }

                        PROCESS -> {
                            val pts = request.long
                            val frames = request.remaining() / 4
                            reply(
                                0,
                                fields(12 + frames * 8) {
                                    putInt(frames)
                                    putLong(pts - 1_000)
                                    repeat(frames * 2) { putFloat(it.toFloat()) }
                                },
                            )
                        }

                        LATENCY -> {
                            reply(0, fields(8) { putLong(480) })
                        }

                        DESCRIBE -> {
                            reply(0, "unnamed, 0 objects, HRIR saf, latency 480 samples".toByteArray())
                        }

                        CLOSE -> {
                            reply(0)
                            return
                        }

                        else -> {
                            reply(-100)
                        }
                    }
                }
            } catch (_: IOException) {
            }
        }

        private fun reply(
            status: Int,
            payload: ByteArray = ByteArray(0),
        ) {
            toSession.write(fields(8) { putInt(status).putInt(payload.size) })
            toSession.write(payload)
            toSession.flush()
        }

        private fun fields(
            bytes: Int,
            write: ByteBuffer.() -> Unit,
        ): ByteArray =
            ByteBuffer
                .allocate(bytes)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply(write)
                .array()

        private fun ByteBuffer.string(): String = String(ByteArray(int).also { get(it) })
    }

    private companion object {
        const val OPEN = 1
        const val SET_OPTION = 2
        const val PROCESS = 3
        const val LATENCY = 5
        const val DESCRIBE = 6
        const val CLOSE = 7
        const val PIPE_BYTES = 1 shl 20
        const val JOIN_MS = 5_000L
    }
}
