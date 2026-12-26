package com.bililitetv.util

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Formats live playback telemetry (Stats for Nerds) without polluting PlayerActivity.
 */
object PlayerStatsFormatter {

    @OptIn(UnstableApi::class)
    fun format(
        exo: ExoPlayer,
        qualityLabel: String,
        cdnIndex: Int,
        cdnTotal: Int,
        onlineText: String,
        danmakuFps: Int = -1,
        danmakuCount: Int = 0
    ): String {
        val vf = exo.videoFormat
        val af = exo.audioFormat
        val res = if (vf != null && vf.width > 0) "${vf.width}×${vf.height}" else "未知"
        val fps = if (vf != null && vf.frameRate > 0f) "%.1f fps".format(vf.frameRate) else "--"
        val vCodec = vf?.sampleMimeType?.substringAfter("/")?.uppercase() ?: "--"
        val vBitrate = if (vf != null && vf.bitrate > 0) "${vf.bitrate / 1000} kbps" else "未知"
        val aCodec = af?.sampleMimeType?.substringAfter("/")?.uppercase() ?: "--"
        val aBitrate = if (af != null && af.bitrate > 0) "${af.bitrate / 1000} kbps" else "未知"
        val aCh = if (af != null && af.channelCount > 0) "${af.channelCount}ch" else ""
        val dropped = exo.videoDecoderCounters?.droppedBufferCount ?: 0
        val dmText = if (danmakuFps >= 0) " · 弹幕 ${danmakuFps}fps (${danmakuCount}条)" else ""
        val onlineLine = if (onlineText.isNotBlank()) "\n在线: $onlineText 人正在看" else ""
        return "画质: $qualityLabel  ·  CDN ${cdnIndex + 1}/${cdnTotal.coerceAtLeast(1)}\n" +
            "视频: $res @ $fps · $vCodec · $vBitrate\n" +
            "音频: $aCodec $aCh · $aBitrate · 丢帧 $dropped$dmText$onlineLine"
    }
}
