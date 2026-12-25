package com.bililitetv.util

import android.media.MediaCodecList
import android.os.Build

/**
 * Hardware-only decoder capability detector (HEVC / AV1 / Dolby Vision).
 * Scans MediaCodecList at most once and caches all results in memory to avoid
 * blocking cold startup with repeated Binder IPC calls.
 */
object CodecHelper {

    @Volatile
    private var initialized = false
    @Volatile
    private var hevcSupported = false
    @Volatile
    private var av1Supported = false
    @Volatile
    private var dvSupported = false

    fun supportsHevc(): Boolean {
        ensureScanned()
        return hevcSupported
    }

    fun supportsAv1(): Boolean {
        ensureScanned()
        return av1Supported
    }

    fun supportsDolbyVision(): Boolean {
        ensureScanned()
        return dvSupported
    }

    private fun ensureScanned() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            runCatching {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                for (info in infos) {
                    if (info.isEncoder) continue
                    val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        info.isHardwareAccelerated
                    } else {
                        val lower = info.name.lowercase()
                        !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
                    }
                    if (!isHw) continue
                    for (type in info.supportedTypes) {
                        when {
                            type.equals("video/hevc", ignoreCase = true) -> hevcSupported = true
                            type.equals("video/av01", ignoreCase = true) -> av1Supported = true
                            type.equals("video/dolby-vision", ignoreCase = true) -> dvSupported = true
                        }
                    }
                }
            }
            initialized = true
        }
    }
}
