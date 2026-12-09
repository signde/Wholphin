// SPDX-License-Identifier: GPL-2.0-or-later
@file:OptIn(UnstableApi::class)

package com.github.damontecres.wholphin.util.omniphony

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import timber.log.Timber
import java.nio.ByteBuffer

class OmniphonyDecoderException(
    message: String,
    cause: Throwable? = null,
) : DecoderException(message, cause)

/**
 * Decodes TrueHD, E-AC-3 (Atmos or not) and DTS (DTS-HD, DTS:X, Auro-3D) with Omniphony's decoder bridges and renders
 * them binaurally for headphones, to stereo float PCM: objects and heights by position, not mixed down. Each session
 * is a helper of the Omniphony add-on's ([OmniphonyAddon]). When the settings change while it plays ([settings], from
 * the player's menu) the session starts again with them.
 */
@Suppress("UNCHECKED_CAST") // SimpleDecoder fills the buffer arrays itself (createInputBuffer, createOutputBuffer)
class OmniphonyDecoder(
    format: Format,
    private val context: Context,
    private val codec: String,
    /** The engine's config (YAML) for a session of these settings. */
    private val config: (OmniphonySettings) -> String,
    /** The settings to render with, read for every packet ([OmniphonyLive]). */
    private val settings: () -> OmniphonySettings,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, OmniphonyDecoderException>(
        arrayOfNulls<DecoderInputBuffer>(BUFFERS) as Array<DecoderInputBuffer>,
        arrayOfNulls<SimpleDecoderOutputBuffer>(BUFFERS) as Array<SimpleDecoderOutputBuffer>,
    ) {
    val sampleRate = format.sampleRate.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
    val channelCount: Int
    private var session: OmniphonySession

    // A helper that ends while it plays (it crashed, or Android ended the add-on) is started again once
    private var helperRestarted = false

    /** The settings asked for last: each is tried once, so settings that do not start are not tried every packet. */
    private var tried: OmniphonySettings
    private val result = LongArray(2)
    private var outputBytes = INITIAL_OUTPUT_BYTES

    // Where the audio passed on so far ends: a session started again goes on from there, with silence for what the
    // old one still held, so the sound stays in step with the picture.
    private var nextOutputUs = C.TIME_UNSET
    private var restarted = false

    // Described when the audio starts and then once a second while it changes: a stream's objects and the head model
    // are known only some way in.
    private var framesSinceDescribed = Long.MAX_VALUE
    private var description: String? = null

    init {
        setInitialInputBufferSize(format.maxInputSize.takeIf { it > 0 } ?: INITIAL_INPUT_BYTES)
        tried = settings()
        session = start(tried)
        channelCount = session.channelCount
    }

    private fun start(settings: OmniphonySettings): OmniphonySession {
        val session =
            OmniphonyAddon.open(context, codec, sampleRate, config(settings))
                ?: throw OmniphonyDecoderException("Omniphony could not start a $codec session")
        // As T5: TrueHD and E-AC-3 decode on a thread of their own, beside the render, on another core. The
        // audio then comes back from a later call, with the pts of the packet it came from.
        if (codec == "truehd" || codec == "eac3") {
            val status = session.setOption("decode_thread", "on")
            if (status != 0) Timber.w("Omniphony: no decode thread (%d)", status)
        }
        Timber.i("Omniphony: %s %d Hz -> %d ch binaural", codec, sampleRate, session.channelCount)
        return session
    }

    /**
     * The settings changed: the session ends and one starts with them (the old one first, with its helper). If the new
     * one does not start, the old settings start again.
     */
    private fun restart(wanted: OmniphonySettings) {
        val previous = tried
        tried = wanted
        session.close()
        session =
            try {
                start(wanted)
            } catch (e: OmniphonyDecoderException) {
                Timber.w("Omniphony: %s with the new settings; back to the previous ones", e.message)
                start(previous)
            }
        restarted = true
        framesSinceDescribed = Long.MAX_VALUE
    }

    override fun getName() = "omniphony-${OmniphonyAddon.version}"

    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer() = SimpleDecoderOutputBuffer { releaseOutputBuffer(it) }

    override fun createUnexpectedDecodeException(error: Throwable) = OmniphonyDecoderException("Unexpected decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): OmniphonyDecoderException? {
        val wanted = settings()
        if (wanted != tried) {
            if (wanted.yaml(null) == tried.yaml(null)) {
                tried = wanted // nothing this session renders changed (binaural or objects on: the renderer's)
            } else {
                try {
                    restart(wanted)
                } catch (e: OmniphonyDecoderException) {
                    return e // not even the previous settings start again
                }
            }
        }
        if (reset) {
            session.reset()
            nextOutputUs = C.TIME_UNSET
            restarted = false
        }
        val input = inputBuffer.data ?: return null
        var output: ByteBuffer
        while (true) {
            output = outputBuffer.init(inputBuffer.timeUs, outputBytes)
            val status =
                session.process(
                    input,
                    input.position(),
                    input.remaining(),
                    inputBuffer.timeUs,
                    output,
                    result,
                )
            when {
                status > 0 -> {
                    outputBytes *= 2
                }

                // too small: the audio is kept for the retry
                status < 0 && session.lost && !helperRestarted -> {
                    // The helper ended: a new one goes on from this packet, after silence for what the old one held
                    Timber.w("Omniphony: the add-on's helper ended; starting it again")
                    helperRestarted = true
                    try {
                        restart(tried)
                    } catch (e: OmniphonyDecoderException) {
                        return e
                    }
                }

                status < 0 -> {
                    return OmniphonyDecoderException("Omniphony could not render a packet ($status)")
                }

                else -> {
                    break
                }
            }
        }

        var frames = result[0].toInt()
        if (frames == 0) {
            outputBuffer.shouldBeSkipped = true // nothing yet (start-up, or the decode thread's first packet)
            return null
        }
        // The audio carries its packet's time, less the engine's own delay; just after a reset that can read as no
        // delay at all, so anything over a second counts as none.
        val latency = session.latencySamples().takeIf { it <= sampleRate } ?: 0L
        var timeUs = result[1] - latency * MICROS_PER_SECOND / sampleRate
        if (restarted) {
            restarted = false
            val silence =
                if (nextOutputUs == C.TIME_UNSET) 0 else ((timeUs - nextOutputUs) * sampleRate / MICROS_PER_SECOND).toInt()
            if (silence in 1 until sampleRate) {
                output = withSilenceBefore(outputBuffer, output, frames, silence)
                timeUs = nextOutputUs
                frames += silence
            }
        }
        output.position(0)
        output.limit(frames * channelCount * Float.SIZE_BYTES)
        outputBuffer.timeUs = timeUs
        nextOutputUs = timeUs + frames * MICROS_PER_SECOND / sampleRate
        describe(frames)
        return null
    }

    /** [frames] of audio rendered into [rendered], moved behind [silence] frames of silence. */
    private fun withSilenceBefore(
        buffer: SimpleDecoderOutputBuffer,
        rendered: ByteBuffer,
        frames: Int,
        silence: Int,
    ): ByteBuffer {
        val frameBytes = channelCount * Float.SIZE_BYTES
        val audio = ByteArray(frames * frameBytes)
        rendered.position(0)
        rendered.get(audio)
        val output = buffer.init(buffer.timeUs, (silence + frames) * frameBytes)
        output.put(ByteArray(silence * frameBytes))
        output.put(audio)
        return output
    }

    private fun describe(frames: Int) {
        if (framesSinceDescribed < sampleRate) {
            framesSinceDescribed += frames
            return
        }
        framesSinceDescribed = frames.toLong()
        val now = session.describe() ?: return
        if (now != description) {
            description = now
            Timber.i("Omniphony: %s", now)
            OmniphonyLive.describe(this, now)
        }
    }

    override fun release() {
        super.release()
        session.close()
        OmniphonyLive.describe(this, null)
    }

    companion object {
        private const val BUFFERS = 16
        private const val DEFAULT_SAMPLE_RATE = 48_000
        private const val INITIAL_INPUT_BYTES = 128 * 1024 // a TrueHD sample is 16 access units together
        private const val INITIAL_OUTPUT_BYTES = 64 * 1024
        private const val MICROS_PER_SECOND = 1_000_000L

        /**
         * Omniphony's codec name for a track the bridges decode, or null: the formats that can carry objects or
         * heights, as T5 routes them. AC-3 carries neither, so it is decoded as before and rendered as PCM
         * ([OmniphonyPcmSink]). Matroska names every DTS track A_DTS, so DTS-HD MA (DTS:X, Auro-3D) and
         * core alike go to the DTS bridge, which decodes both.
         */
        fun codecFor(mimeType: String?): String? =
            when (mimeType) {
                MimeTypes.AUDIO_TRUEHD -> "truehd"
                MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
                MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "dts"
                else -> null
            }
    }
}
