package com.github.damontecres.wholphin.util

/** Synthetic TrueHD access units: only the fields the MAT packer reads are real. */
internal object TrueHdTestStreams {
    fun accessUnit(
        frameTime: Int,
        size: Int,
        majorSync: Boolean = false,
        ratebits: Int = 0,
        outputTiming: Int? = null,
    ): ByteArray {
        val au = ByteArray(size) { (it * 7 + frameTime).toByte() }
        au[0] = ((size / 2) shr 8 and 0x0f).toByte()
        au[1] = (size / 2).toByte()
        au[2] = (frameTime shr 8).toByte()
        au[3] = frameTime.toByte()
        if (majorSync) {
            for (i in 4 until 38) au[i] = 0
            au[4] = 0xF8.toByte()
            au[5] = 0x72
            au[6] = 0x6F
            au[7] = 0xBA.toByte()
            au[8] = (ratebits shl 4).toByte()
            au[20] = 0x10 // one substream
            // au[29] bit 0 clear: no major sync extension. au[32..33]: the substream's directory entry.
            if (outputTiming != null) {
                au[34] = 0xC0.toByte() // block header and restart header present
                au[36] = (outputTiming shr 8).toByte()
                au[37] = outputTiming.toByte()
            }
        } else if (au[4] == 0xF8.toByte()) {
            au[4] = 0
        }
        return au
    }

    /** Access units of 2560 bytes, one MAT slot each, with a major sync and output timing every 8th. */
    fun steadyStream(
        accessUnits: Int,
        frameSamples: Int = 40,
        ratebits: Int = 0,
    ): List<ByteArray> =
        List(accessUnits) {
            val major = it % 8 == 0
            accessUnit(
                frameTime = (it * frameSamples) and 0xffff,
                size = 2560,
                majorSync = major,
                ratebits = ratebits,
                outputTiming = if (major) ((it + 1) * frameSamples) and 0xffff else null,
            )
        }
}
