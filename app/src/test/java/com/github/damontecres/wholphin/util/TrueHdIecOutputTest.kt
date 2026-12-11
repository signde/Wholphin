@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.media.AudioFormat
import android.media.AudioTrack
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrueHdIecOutputTest {
    private val trueHd =
        AudioOutputProvider.OutputConfig
            .Builder()
            .setEncoding(C.ENCODING_DOLBY_TRUEHD)
            .setSampleRate(48000)
            .setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
            .setBufferSize(768000)
            .build()

    @Test
    fun otherFormatsOffloadAndTunnelingGoToTheDelegateUnchanged() {
        val delegate = mockk<AudioOutputProvider>()
        val output = mockk<AudioOutput>()
        val captured = slot<AudioOutputProvider.OutputConfig>()
        every { delegate.getAudioOutput(capture(captured)) } returns output
        val provider = TrueHdIecOutputProvider(delegate, TrueHdIecTrackFormat())
        for (config in listOf(
            trueHd.buildUpon().setEncoding(C.ENCODING_E_AC3).build(),
            trueHd.buildUpon().setEncoding(C.ENCODING_DTS_HD).build(),
            trueHd.buildUpon().setIsOffload(true).build(),
            trueHd.buildUpon().setIsTunneling(true).build(),
        )) {
            assertSame(output, provider.getAudioOutput(config))
            assertSame(config, captured.captured)
        }
    }

    @Test
    fun trueHdGetsAnIecTrackAtTheBurstRate() {
        for ((trueHdRate, burstRate) in listOf(48000 to 192000, 96000 to 192000, 44100 to 176400, 88200 to 176400)) {
            val delegate = mockk<AudioOutputProvider>()
            val captured = slot<AudioOutputProvider.OutputConfig>()
            every { delegate.getAudioOutput(capture(captured)) } returns iecOutput()
            val provider = TrueHdIecOutputProvider(delegate, TrueHdIecTrackFormat())

            val output = provider.getAudioOutput(trueHd.buildUpon().setSampleRate(trueHdRate).build())

            assertTrue(output is TrueHdIecAudioOutput)
            assertEquals(trueHdRate, output.sampleRate)
            assertEquals(C.ENCODING_PCM_16BIT, captured.captured.encoding)
            assertEquals(burstRate, captured.captured.sampleRate)
            assertEquals(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND, captured.captured.channelMask)
            assertEquals(0, captured.captured.bufferSize % TrueHdMatPacker.BURST_SIZE)
        }
    }

    @Test
    fun theTrackIsSwitchedToIec61937OnlyWhileTheProviderBuildsIt() {
        val trackFormat = TrueHdIecTrackFormat()
        val config =
            trueHd
                .buildUpon()
                .setEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(192000)
                .build()
        val outside = mockk<AudioTrack.Builder>(relaxed = true)
        trackFormat.builderModifier.accept(outside, config)
        verify(exactly = 0) { outside.setAudioFormat(any()) }

        val inside = mockk<AudioTrack.Builder>(relaxed = true)
        val format = slot<AudioFormat>()
        every { inside.setAudioFormat(capture(format)) } returns inside
        trackFormat.iec61937 { trackFormat.builderModifier.accept(inside, config) }

        assertEquals(AudioFormat.ENCODING_IEC61937, format.captured.encoding)
        assertEquals(192000, format.captured.sampleRate)
        assertEquals(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND, format.captured.channelMask)
    }

    @Test
    fun aTrackThatIsNotIec61937IsReleasedAndRawTrueHdUsed() {
        val delegate = mockk<AudioOutputProvider>()
        val pcm = iecOutput(AudioFormat.ENCODING_PCM_16BIT)
        val raw = mockk<AudioOutput>()
        every { delegate.getAudioOutput(match { it.encoding == C.ENCODING_PCM_16BIT }) } returns pcm
        every { delegate.getAudioOutput(trueHd) } returns raw

        assertSame(raw, TrueHdIecOutputProvider(delegate, TrueHdIecTrackFormat()).getAudioOutput(trueHd))
        verify { pcm.release() }
    }

    @Test
    fun aRefusedIecTrackFallsBackToRawTrueHd() {
        val delegate = mockk<AudioOutputProvider>()
        val raw = mockk<AudioOutput>()
        every { delegate.getAudioOutput(match { it.encoding == C.ENCODING_PCM_16BIT }) } throws
            AudioOutputProvider.InitializationException()
        every { delegate.getAudioOutput(trueHd) } returns raw

        assertSame(raw, TrueHdIecOutputProvider(delegate, TrueHdIecTrackFormat()).getAudioOutput(trueHd))
    }

    @Test
    fun aBufferIsPackedWholeAndRetriedUntilItsBurstsAreWritten() {
        val track = mockk<AudioOutput>(relaxed = true)
        val written = mutableListOf<Int>()
        // The track takes one burst per call
        every { track.write(any(), any(), any()) } answers {
            val pending = firstArg<ByteBuffer>()
            val take = minOf(pending.remaining(), TrueHdMatPacker.BURST_SIZE)
            written += take
            pending.position(pending.position() + take)
            !pending.hasRemaining()
        }
        val output = TrueHdIecAudioOutput(track, 48000)
        // More bursts from one buffer than the pending buffer first holds (two)
        val stream = TrueHdTestStreams.steadyStream(72)
        val bursts = burstCount(stream)
        assertTrue(bursts >= 3)
        val buffer = trueHdBuffer(stream)

        repeat(bursts - 1) { assertFalse(output.write(buffer, 4, 0)) }
        assertFalse(buffer.hasRemaining())
        assertTrue(output.write(buffer, 4, 0))
        assertEquals(List(bursts) { TrueHdMatPacker.BURST_SIZE }, written)
    }

    @Test
    fun aNewBufferWaitsWhileBurstsArePending() {
        val track = mockk<AudioOutput>(relaxed = true)
        var accept = false
        every { track.write(any(), any(), any()) } answers {
            val pending = firstArg<ByteBuffer>()
            if (accept) pending.position(pending.limit())
            !pending.hasRemaining()
        }
        val output = TrueHdIecAudioOutput(track, 48000)
        val stream = TrueHdTestStreams.steadyStream(96)
        val first = trueHdBuffer(stream.subList(0, 48))
        val second = trueHdBuffer(stream.subList(48, 96))

        assertFalse(output.write(first, 3, 0))
        // Out of contract, but must not lose the first buffer's bursts
        assertFalse(output.write(second, 3, 0))
        assertTrue(second.hasRemaining())
        accept = true
        assertFalse(output.write(second, 3, 0))
        assertTrue(output.write(second, 3, 0))
        assertFalse(second.hasRemaining())
    }

    @Test
    fun flushDropsPendingBurstsAndThePackersState() {
        val track = mockk<AudioOutput>(relaxed = true)
        every { track.write(any(), any(), any()) } returns false
        val output = TrueHdIecAudioOutput(track, 48000)
        assertFalse(output.write(trueHdBuffer(TrueHdTestStreams.steadyStream(48)), 3, 0))

        output.flush()

        verify { track.flush() }
        // Nothing pending: an empty buffer is handled at once, without writing to the track
        assertTrue(output.write(ByteBuffer.allocateDirect(0), 0, 0))
        verify(exactly = 1) { track.write(any(), any(), any()) }
    }

    @Test
    fun reportsTrueHdTimingAndKeepsTheBurstsAtUnity() {
        val track = mockk<AudioOutput>(relaxed = true)
        every { track.sampleRate } returns 192000
        every { track.bufferSizeInFrames } returns 38400L // 200 ms
        val output = TrueHdIecAudioOutput(track, 48000)

        assertEquals(48000, output.sampleRate)
        // Media3 divides by TrueHD's maximum byte rate: 200 ms of it
        assertEquals(612500L, output.bufferSizeInFrames)
        output.setVolume(0.5f)
        verify(exactly = 0) { track.setVolume(any()) }
    }

    private fun burstCount(stream: List<ByteArray>): Int {
        val packer = TrueHdMatPacker()
        var bursts = 0
        for (au in stream) {
            packer.pack(au, 0, au.size)
            while (packer.nextBurst() != null) bursts++
        }
        return bursts
    }

    private fun iecOutput(encoding: Int = AudioFormat.ENCODING_IEC61937): AudioTrackAudioOutput {
        val track = mockk<AudioTrack>()
        every { track.audioFormat } returns encoding
        return mockk<AudioTrackAudioOutput>(relaxed = true).also { every { it.audioTrack } returns track }
    }

    private fun trueHdBuffer(accessUnits: List<ByteArray>): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(accessUnits.sumOf { it.size }).order(ByteOrder.nativeOrder())
        for (au in accessUnits) buffer.put(au)
        buffer.flip()
        return buffer
    }
}
