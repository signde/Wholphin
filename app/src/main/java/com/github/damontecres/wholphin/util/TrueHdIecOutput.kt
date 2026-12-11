@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.extractor.Ac3Util
import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.function.BiConsumer

/**
 * Switches the AudioTrack being built to IEC 61937 while [iec61937] runs. Media3 is asked for a 16-bit
 * 8-channel PCM output at the burst rate, so it times the track as PCM, as Kodi times its IEC output.
 * Set [builderModifier] on the AudioTrackAudioOutputProvider. Playback thread only.
 */
internal class TrueHdIecTrackFormat {
    private var building = false

    val builderModifier =
        BiConsumer<AudioTrack.Builder, AudioOutputProvider.OutputConfig> { builder, config ->
            if (building) {
                builder.setAudioFormat(
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_IEC61937)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(config.channelMask)
                        .build(),
                )
            }
        }

    fun <T> iec61937(build: () -> T): T {
        building = true
        try {
            return build()
        } finally {
            building = false
        }
    }
}

/**
 * TrueHD passthrough packed by the app, as Kodi's IEC packer does: [TrueHdMatPacker] (Kodi's MAT packer with its
 * seamless-branch handling) turns the access units into MAT frames, played as IEC 61937 bursts. Without it Fire OS
 * gets raw TrueHD and packs MAT in its own Dolby encoder. Any other format goes to [delegate] unchanged, and so does
 * TrueHD if Fire OS refuses the IEC 61937 track.
 */
internal class TrueHdIecOutputProvider(
    private val delegate: AudioOutputProvider,
    private val trackFormat: TrueHdIecTrackFormat,
) : AudioOutputProvider by delegate {
    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (config.encoding != C.ENCODING_DOLBY_TRUEHD || config.isOffload || config.isTunneling ||
            Build.VERSION.SDK_INT < 24
        ) {
            return delegate.getAudioOutput(config)
        }
        val burstRate = if (config.sampleRate % 44100 == 0) 176400 else 192000
        val iecConfig =
            config
                .buildUpon()
                .setEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(burstRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
                .setBufferSize(BUFFER_BURSTS * TrueHdMatPacker.BURST_SIZE)
                .setUsePlaybackParameters(false)
                .build()
        val output =
            try {
                trackFormat.iec61937 { delegate.getAudioOutput(iecConfig) }
            } catch (e: AudioOutputProvider.InitializationException) {
                Timber.w(e, "TrueHD: no IEC 61937 track at %d Hz, raw TrueHD to Fire OS instead", burstRate)
                return delegate.getAudioOutput(config)
            }
        val encoding = (output as? AudioTrackAudioOutput)?.audioTrack?.audioFormat
        if (encoding != AudioFormat.ENCODING_IEC61937) {
            // Never play bursts on a track that would take them for PCM
            output.release()
            Timber.w("TrueHD: track encoding %s is not IEC 61937, raw TrueHD to Fire OS instead", encoding)
            return delegate.getAudioOutput(config)
        }
        Timber.i("TrueHD %d Hz: MAT packed by the app, IEC 61937 at %d Hz", config.sampleRate, burstRate)
        return TrueHdIecAudioOutput(output, config.sampleRate)
    }

    private companion object {
        const val BUFFER_BURSTS = 10 // 200 ms
    }
}

/**
 * The TrueHD output Media3 sees: takes TrueHD access units, writes MAT bursts to [output], the IEC 61937 track as
 * 16-bit PCM. Reports the TrueHD sample rate, so Media3's frame counts stay in TrueHD frames.
 */
internal class TrueHdIecAudioOutput(
    private val output: AudioOutput,
    private val trueHdSampleRate: Int,
) : AudioOutput by output {
    private val packer = TrueHdMatPacker { Timber.i("TrueHD MAT: %s", it) }
    private var pending = burstBuffer(2).apply { limit(0) }
    private var accessUnits = ByteArray(0)

    override fun write(
        buffer: ByteBuffer,
        encodedAccessUnitCount: Int,
        presentationTimeUs: Long,
    ): Boolean {
        // A buffer is packed whole on its first call; until its bursts are all written it is retried empty.
        if (!pending.hasRemaining() && buffer.hasRemaining()) pack(buffer)
        if (pending.hasRemaining()) output.write(pending, 1, presentationTimeUs)
        return !pending.hasRemaining() && !buffer.hasRemaining()
    }

    private fun pack(buffer: ByteBuffer) {
        val size = buffer.remaining()
        if (accessUnits.size < size) accessUnits = ByteArray(size)
        buffer.get(accessUnits, 0, size)
        var pos = 0
        while (pos + 4 <= size) {
            val length = ((accessUnits[pos].toInt() and 0x0f) shl 8 or (accessUnits[pos + 1].toInt() and 0xff)) * 2
            if (length < 4 || pos + length > size) {
                Timber.w("TrueHD: bad access unit length %d at %d of %d, rest of buffer dropped", length, pos, size)
                break
            }
            packer.pack(accessUnits, pos, length)
            pos += length
        }
        pending.clear()
        while (true) {
            val burst = packer.nextBurst() ?: break
            if (pending.remaining() < burst.size) {
                val bigger = burstBuffer(pending.capacity() / TrueHdMatPacker.BURST_SIZE * 2)
                pending.flip()
                bigger.put(pending)
                pending = bigger
            }
            pending.put(burst)
        }
        pending.flip()
    }

    override fun flush() {
        packer.reset()
        pending.clear().limit(0)
        output.flush()
    }

    // Bursts are data: a volume applied to them would corrupt them, as for any passthrough
    override fun setVolume(volume: Float) = Unit

    override fun getSampleRate(): Int = trueHdSampleRate

    // Media3 divides a passthrough buffer size by the format's maximum byte rate to get its duration
    override fun getBufferSizeInFrames(): Long = output.bufferSizeInFrames * Ac3Util.TRUEHD_MAX_RATE_BYTES_PER_SECOND / output.sampleRate

    private fun burstBuffer(bursts: Int): ByteBuffer =
        ByteBuffer
            .allocateDirect(bursts * TrueHdMatPacker.BURST_SIZE)
            .order(ByteOrder.nativeOrder())
}
