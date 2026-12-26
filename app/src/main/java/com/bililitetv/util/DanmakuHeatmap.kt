package com.bililitetv.util

import com.bililitetv.model.DanmakuItem
import kotlin.math.ceil

/**
 * Computes a smooth, normalized danmaku density curve ("高能进度条") across a video's timeline.
 */
object DanmakuHeatmap {

    const val DEFAULT_BUCKETS = 72
    private const val MIN_ITEMS_FOR_CURVE = 8
    private const val MIN_DURATION_SEC = 10.0

    fun computeNormalizedCurve(
        items: List<DanmakuItem>,
        durationSec: Double,
        bucketCount: Int = DEFAULT_BUCKETS
    ): FloatArray {
        if (items.size < MIN_ITEMS_FOR_CURVE || durationSec < MIN_DURATION_SEC || bucketCount < 8) {
            return FloatArray(0)
        }
        val raw = FloatArray(bucketCount)
        var validCount = 0
        for (item in items) {
            val t = item.timeSec
            if (t < 0.0 || t > durationSec) continue
            val idx = ((t / durationSec) * bucketCount).toInt().coerceIn(0, bucketCount - 1)
            raw[idx] += 1f
            validCount++
        }
        if (validCount < MIN_ITEMS_FOR_CURVE) return FloatArray(0)

        // 3-point weighted smoothing [0.25, 0.5, 0.25] for fluid Bilibili-style curve
        val smoothed = FloatArray(bucketCount)
        for (i in 0 until bucketCount) {
            val left = raw[(i - 1).coerceAtLeast(0)]
            val mid = raw[i]
            val right = raw[(i + 1).coerceAtMost(bucketCount - 1)]
            smoothed[i] = left * 0.25f + mid * 0.5f + right * 0.25f
        }

        // Normalize using 95th percentile peak so one extreme burst doesn't flatten other highlights
        val sorted = smoothed.sortedArray()
        val p95Index = (ceil(bucketCount * 0.95).toInt() - 1).coerceIn(0, bucketCount - 1)
        val peak = sorted[p95Index].coerceAtLeast(1f)

        val out = FloatArray(bucketCount)
        for (i in 0 until bucketCount) {
            val v = (smoothed[i] / peak).coerceIn(0f, 1f)
            out[i] = if (v > 0f) v.coerceAtLeast(0.06f) else 0f
        }
        return out
    }
}
