@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import timber.log.Timber
import java.nio.ByteBuffer

internal class DuneAudioOutputProvider(
    context: Context,
    private val normal: AudioOutputProvider = AudioTrackAudioOutputProvider.Builder(context).build(),
) : AudioOutputProvider by normal {
    private val carrier =
        AudioTrackAudioOutputProvider
            .Builder(context)
            .setAudioTrackBuilderModifier { builder, config ->
                builder.setAudioFormat(
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_IEC61937)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(config.channelMask)
                        .build(),
                )
            }.build()

    private var activeMat: MatOutput? = null

    private var dtsCoreRate = 0

    fun wrap(sink: AudioSink): AudioSink =
        object : ForwardingAudioSink(sink) {
            private var dtsTrackRate = 0

            override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
                super.configure(audioSinkConfig)
                val format = audioSinkConfig.format
                dtsTrackRate = if (format.sampleMimeType == MimeTypes.AUDIO_DTS_HD) format.sampleRate else 0
            }

            override fun handleBuffer(
                buffer: ByteBuffer,
                presentationTimeUs: Long,
                encodedAccessUnitCount: Int,
            ): Boolean {
                // Output initialization happens inside handleBuffer. Inspect the core before opening
                // the IEC track so other DTS variants can keep using the platform output.
                dtsCoreRate = if (dtsTrackRate > 0) DtsHdIecPacker.coreRate(buffer) else 0
                // Media3 counts samples in the DTS core but uses the HD track rate as its clock.
                // A 96 kHz extension over a 48 kHz core represents twice as many output samples.
                val ratio = if (dtsCoreRate > 0 && dtsTrackRate % dtsCoreRate == 0) dtsTrackRate / dtsCoreRate else 1
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount * ratio)
            }

            override fun playToEndOfStream() {
                val output = activeMat
                try {
                    if (output?.drainTail() != false) super.playToEndOfStream()
                } catch (error: AudioOutput.WriteException) {
                    val format =
                        Format
                            .Builder()
                            .setSampleMimeType(
                                MimeTypes.AUDIO_TRUEHD,
                            ).setSampleRate(output?.sampleRate ?: Format.NO_VALUE)
                            .build()
                    throw AudioSink.WriteException(error.errorCode, format, error.isRecoverable)
                }
            }
        }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        activeMat = null
        if (config.isOffload || config.isTunneling) return normal.getAudioOutput(config)
        val carrierRate =
            when (config.encoding) {
                C.ENCODING_DOLBY_TRUEHD -> {
                    if (config.sampleRate in listOf(48000, 96000, 192000)) 192000 else 0
                }

                C.ENCODING_DTS_HD -> {
                    if (dtsCoreRate > 0 && config.sampleRate % dtsCoreRate == 0) dtsCoreRate * 4 else 0
                }

                else -> {
                    0
                }
            }
        if (carrierRate == 0) return normal.getAudioOutput(config)

        // Media3 tracks the carrier in 16-byte frames. Android must open it as IEC, including when HDMI disappears.
        val carrierConfig =
            config
                .buildUpon()
                .setEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(carrierRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                .setBufferSize(16 * TrueHdMatPacker.BURST_BYTES)
                .build()
        return try {
            val out = carrier.getAudioOutput(carrierConfig)
            if (config.encoding == C.ENCODING_DTS_HD) {
                Timber.i("Dune DTS-HD IEC carrier opened")
                DtsOutput(out, config.sampleRate)
            } else {
                Timber.i("Dune TrueHD IEC carrier opened")
                MatOutput(out, config.sampleRate).also { activeMat = it }
            }
        } catch (error: AudioOutputProvider.InitializationException) {
            Timber.w(error, "HDMI IEC carrier unavailable, using platform passthrough")
            normal.getAudioOutput(config)
        }
    }

    override fun release() {
        carrier.release()
        normal.release()
    }

    private class DtsOutput(
        private val out: AudioOutput,
        private val sourceRate: Int,
    ) : AudioOutput by out {
        private val packer = DtsHdIecPacker()
        private var pending: ByteBuffer? = null

        override fun getSampleRate(): Int = sourceRate

        override fun getBufferSizeInFrames(): Long = out.bufferSizeInFrames * sourceRate / out.sampleRate

        override fun setVolume(volume: Float) = out.setVolume(if (volume == 0f) 0f else 1f)

        override fun flush() {
            pending = null
            out.flush()
        }

        override fun write(
            buffer: ByteBuffer,
            encodedAccessUnitCount: Int,
            presentationTimeUs: Long,
        ): Boolean {
            val burst = pending ?: packer.pack(buffer) ?: throw AudioOutput.WriteException(AudioTrack.ERROR_BAD_VALUE, false)
            if (!out.write(burst, 1, presentationTimeUs)) {
                pending = burst
                return false
            }
            pending = null
            buffer.position(buffer.limit())
            return true
        }
    }

    private class MatOutput(
        private val out: AudioOutput,
        private val sourceRate: Int,
    ) : AudioOutput by out {
        private var packer = TrueHdMatPacker()
        private var pending: ByteBuffer? = null
        private var consumed = 0
        private var tail: ByteBuffer? = null

        private var released = false

        override fun release() {
            released = true
            out.release()
        }

        fun drainTail(): Boolean {
            if (released) return true
            val burst = tail ?: packer.finish() ?: return true
            if (!out.write(burst, 1, C.TIME_UNSET)) {
                tail = burst
                return false
            }
            tail = null
            return true
        }

        override fun getSampleRate(): Int = sourceRate

        override fun getBufferSizeInFrames(): Long = out.bufferSizeInFrames * sourceRate / 192000

        override fun setVolume(volume: Float) = out.setVolume(if (volume == 0f) 0f else 1f)

        override fun flush() {
            pending = null
            tail = null
            consumed = 0
            packer = TrueHdMatPacker()
            out.flush()
        }

        override fun write(
            buffer: ByteBuffer,
            encodedAccessUnitCount: Int,
            presentationTimeUs: Long,
        ): Boolean {
            while (buffer.hasRemaining()) {
                if (pending == null) {
                    val start = buffer.position()
                    if (buffer.remaining() < 4) throw AudioOutput.WriteException(AudioTrack.ERROR_BAD_VALUE, false)
                    val size = (((buffer.get(start).toInt() and 15) shl 8) or (buffer.get(start + 1).toInt() and 255)) * 2
                    if (size !in 4..buffer.remaining()) throw AudioOutput.WriteException(AudioTrack.ERROR_BAD_VALUE, false)
                    pending = packer.pack(buffer, size)
                    if (pending == null) continue
                    consumed = size
                    buffer.position(start)
                }
                if (!out.write(checkNotNull(pending), 1, presentationTimeUs)) return false
                buffer.position(buffer.position() + consumed)
                pending = null
            }
            return true
        }
    }
}
