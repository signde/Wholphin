// SPDX-License-Identifier: GPL-2.0-or-later
@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

open class FireTvVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val nativeFel: Boolean,
) : MediaCodecVideoRenderer(builder) {
    // Switching from a placeholder to the display can stall the Cube's DV decoder
    // before its first frame (#7). Let Media3 wait for the display surface instead.
    override fun shouldUsePlaceholderSurface(codecInfo: MediaCodecInfo): Boolean =
        if (nativeFel && codecInfo.name == "OMX.amlogic.dolby-vision.dvhe.decoder") {
            false
        } else {
            super.shouldUsePlaceholderSurface(codecInfo)
        }
}
