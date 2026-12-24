package com.bililitetv.util

import android.media.MediaCodecList
import android.os.Build

/**
 * Hardware-only decoder capability detector (HEVC / AV1 / Dolby Vision).
 * Filters out software codecs (e.g. c2.android.av1.decoder) on Android 10+ to prevent 4K CPU stutter.
 */
object CodecHelper {

    fun supportsHevc(): Boolean = hasHardwareDecoder("video/hevc")

    fun supportsAv1(): Boolean = hasHardwareDecoder("video/av01")

    fun supportsDolbyVision(): Boolean = hasHardwareDecoder("video/dolby-vision")

    private fun hasHardwareDecoder(mime: String): Boolean {
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                if (info.isEncoder) return@any false
                if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) return@any false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
                }
            }
        }.getOrDefault(false)
    }
}
