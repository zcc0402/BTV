package com.bililitetv.util

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure PCM16 metering, WAV header construction, and voice-activity verdict helpers
 * for Phase 0 microphone capture diagnostics (16 kHz mono 16-bit PCM).
 */
object VoiceMicProbeMath {

    const val SAMPLE_RATE_HZ = 16_000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16

    // KeyEvent constants duplicated as raw ints so this helper stays JVM unit-testable without Android runtime
    const val KEYCODE_SEARCH = 84
    const val KEYCODE_HEADSETHOOK = 79
    const val KEYCODE_MUTE = 91
    const val KEYCODE_ASSIST = 219
    const val KEYCODE_VOICE_ASSIST = 231

    data class PcmLevel(
        val rms: Double,
        val peak: Int,
        val rmsDbfs: Double,
        val peakDbfs: Double,
        val meterPercent: Int
    )

    enum class AudioVerdict(val badge: String, val detail: String) {
        VOICE_DETECTED("✅ 检测到有效人声", "电平与峰值均达到人声阈值"),
        WEAK_OR_NOISE("⚠️ 信号偏弱/底噪", "检测到微弱波形，请靠近麦克风或切换音源复测"),
        SILENT("❌ 无有效声音", "全静音或未拿到有效麦克风音频流")
    }

    fun analyzePcm16(samples: ShortArray, count: Int = samples.size): PcmLevel {
        val n = count.coerceIn(0, samples.size)
        if (n <= 0) {
            return PcmLevel(0.0, 0, -96.0, -96.0, 0)
        }
        var sumSq = 0.0
        var peak = 0
        for (i in 0 until n) {
            val s = samples[i].toInt()
            val abs = if (s == Short.MIN_VALUE.toInt()) 32767 else kotlin.math.abs(s)
            if (abs > peak) peak = abs
            sumSq += s.toDouble() * s.toDouble()
        }
        val rms = sqrt(sumSq / n.toDouble())
        val rmsDbfs = toDbfs(rms)
        val peakDbfs = toDbfs(peak.toDouble())
        // Map -60 dBFS..0 dBFS linearly into 0..100% for readable TV level bar
        val meterPct = (((rmsDbfs + 60.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)
        return PcmLevel(
            rms = rms,
            peak = peak,
            rmsDbfs = rmsDbfs,
            peakDbfs = peakDbfs,
            meterPercent = meterPct
        )
    }

    fun toDbfs(amplitude: Double): Double {
        if (amplitude <= 0.5) return -96.0
        val ratio = (amplitude / 32767.0).coerceIn(1e-5, 1.0)
        return (20.0 * log10(ratio)).coerceIn(-96.0, 0.0)
    }

    fun judgeVoiceActivity(maxPeak: Int, maxRms: Double): AudioVerdict = when {
        maxPeak >= 1200 && maxRms >= 220.0 -> AudioVerdict.VOICE_DETECTED
        maxPeak >= 260 || maxRms >= 60.0 -> AudioVerdict.WEAK_OR_NOISE
        else -> AudioVerdict.SILENT
    }

    fun isVoiceRelatedKeyCode(keyCode: Int): Boolean =
        keyCode == KEYCODE_VOICE_ASSIST ||
            keyCode == KEYCODE_ASSIST ||
            keyCode == KEYCODE_SEARCH ||
            keyCode == KEYCODE_MUTE ||
            keyCode == KEYCODE_HEADSETHOOK

    fun buildWavHeader(
        pcmDataBytes: Int,
        sampleRate: Int = SAMPLE_RATE_HZ,
        channels: Int = CHANNELS,
        bitsPerSample: Int = BITS_PER_SAMPLE
    ): ByteArray {
        val safeDataLen = pcmDataBytes.coerceAtLeast(0)
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = (channels * (bitsPerSample / 8)).toShort()
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + safeDataLen)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16) // PCM fmt chunk size
        buf.putShort(1) // AudioFormat = 1 (PCM)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign)
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(safeDataLen)
        return buf.array()
    }
}
