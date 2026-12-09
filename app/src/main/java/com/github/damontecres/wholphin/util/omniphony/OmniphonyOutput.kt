// SPDX-License-Identifier: GPL-2.0-or-later
package com.github.damontecres.wholphin.util.omniphony

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.github.damontecres.wholphin.util.usb.UsbDirect
import timber.log.Timber

/**
 * Where Omniphony renders to. It renders only for headphones: on HDMI the player keeps passthrough and its decoders,
 * as before.
 */
object OmniphonyOutput {
    // AudioDeviceInfo's TYPE_USB_HEADSET (API 26), TYPE_HEARING_AID (28) and TYPE_BLE_HEADSET (31), by value
    private const val TYPE_USB_HEADSET = 22
    private const val TYPE_HEARING_AID = 23
    private const val TYPE_BLE_HEADSET = 26

    private val HEADPHONE_TYPES =
        setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_DEVICE, // a USB DAC without a microphone
            TYPE_USB_HEADSET,
            TYPE_HEARING_AID,
            TYPE_BLE_HEADSET,
        )

    /** The player's audio: media, a film (PlayerFactory). */
    private val MEDIA =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

    private const val PROBE_RATE = 48_000

    /** The route last logged, to log only its changes. */
    @Volatile
    private var logged: String? = null

    /**
     * Whether the player's audio plays on headphones: the device Android routes media to now is wired, USB or
     * Bluetooth headphones. Headphones that are connected while media goes elsewhere (HDMI chosen) do not count. Only
     * when Android does not say where media goes, any headphones connected count.
     */
    fun playsOnHeadphones(context: Context): Boolean {
        // A USB DAC the player holds for direct output plays to headphones, though Android no longer lists it
        if (UsbDirect.holding) return true
        val audioManager = context.getSystemService(AudioManager::class.java) ?: return false
        val route = mediaRoute(audioManager)
        val devices = route ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val headphones = devices.any { it.type in HEADPHONE_TYPES }
        val described =
            (if (route == null) "unknown; connected: " else "") +
                devices.joinToString { "${it.productName} (type ${it.type})" }
        if (described != logged) {
            logged = described
            Timber.i("Omniphony: media plays on %s: %s", described, if (headphones) "headphones" else "not headphones")
        }
        return headphones
    }

    /** The devices media plays on now, as Android routes it; null when it does not say. */
    private fun mediaRoute(audioManager: AudioManager): List<AudioDeviceInfo>? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audioManager.getAudioDevicesForAttributes(MEDIA).takeIf { it.isNotEmpty() }
        } else {
            probedRoute()?.let(::listOf)
        }

    /**
     * Before Android 13, where a track for the player's audio is routed: one is made, never started, and released at
     * once. Android chooses its output, and so its device, when it is made.
     */
    private fun probedRoute(): AudioDeviceInfo? {
        val format =
            AudioFormat
                .Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(PROBE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
        val bufferSize =
            AudioTrack.getMinBufferSize(PROBE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (bufferSize <= 0) return null
        val track =
            runCatching {
                AudioTrack
                    .Builder()
                    .setAudioAttributes(MEDIA)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return null
        return try {
            track.routedDevice
        } catch (e: IllegalStateException) {
            Timber.w(e, "Omniphony: no route from a probe track")
            null
        } finally {
            track.release()
        }
    }
}
