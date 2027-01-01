package com.bililitetv.util

import com.bililitetv.model.DanmakuItem
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Computes a smooth, normalized danmaku density curve ("高能进度条") across a video's timeline.
 * Supports raw per-segment timestamp arrays (immune to repeat-merge compression and 15k display caps),
 * adaptive bucket resolution by video duration, and robust peak normalization.
 */
object DanmakuHeatmap {

    const val DEFAULT_BUCKETS = 72
    const val MAX_BACKFILL_SEGMENTS = 20
    private const val MIN_ITEMS_FOR_CURVE = 8
    private const val MIN_DURATION_SEC = 10.0
    private val MERGE_SUFFIX_REGEX = Regex("\\s×(\\d+)$")

    fun recommendedBucketCount(durationSec: Double): Int = when {
        durationSec < 60.0 -> 40
        durationSec < 600.0 -> 72
        durationSec < 1800.0 -> 96
        else -> 120
    }

    /**
     * Recovers original burst count when a merged DanmakuItem ("前方高能 ×50") is passed directly.
     */
    fun extractMergedWeight(text: String): Float {
        val m = MERGE_SUFFIX_REGEX.find(text) ?: return 1f
        val count = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 1
        return count.coerceIn(1, 500).toFloat()
    }

    /**
     * Selects missing 6-minute segment indices (1-based) to backfill full-video heatmap coverage.
     * Covers every missing segment up to [maxTotalSegments], or uniformly samples across ultra-long videos.
     */
    fun selectBackfillSegments(
        totalSegments: Int,
        loadedSegments: Set<Int>,
        maxTotalSegments: Int = MAX_BACKFILL_SEGMENTS
    ): List<Int> {
        if (totalSegments <= 1 || maxTotalSegments <= 0) return emptyList()
        val targetSegments: List<Int> = if (totalSegments <= maxTotalSegments) {
            (1..totalSegments).toList()
        } else {
            val picked = LinkedHashSet<Int>(maxTotalSegments)
            picked.add(1)
            picked.add(totalSegments)
            val interiorSlots = (maxTotalSegments - 2).coerceAtLeast(0)
            for (i in 1..interiorSlots) {
                val seg = 1 + ((i.toDouble() * (totalSegments - 1)) / (interiorSlots + 1)).roundToInt()
                picked.add(seg.coerceIn(1, totalSegments))
            }
            picked.sorted()
        }
        return targetSegments.filter { it !in loadedSegments }
    }

    fun computeNormalizedCurve(
        items: List<DanmakuItem>,
        durationSec: Double,
        bucketCount: Int = recommendedBucketCount(durationSec)
    ): FloatArray {
        if (items.isEmpty() || durationSec < MIN_DURATION_SEC || bucketCount < 8) {
            return FloatArray(0)
        }
        val raw = FloatArray(bucketCount)
        var weightedCount = 0f
        for (item in items) {
            val t = item.timeSec
            if (t < 0.0 || t > durationSec) continue
            val idx = ((t / durationSec) * bucketCount).toInt().coerceIn(0, bucketCount - 1)
            val w = extractMergedWeight(item.text)
            raw[idx] += w
            weightedCount += w
        }
        if (weightedCount < MIN_ITEMS_FOR_CURVE) return FloatArray(0)
        return normalizeRawBuckets(raw)
    }

    fun computeNormalizedCurveFromSegments(
        segmentTimestamps: Collection<FloatArray>,
        durationSec: Double,
        bucketCount: Int = recommendedBucketCount(durationSec)
    ): FloatArray {
        if (segmentTimestamps.isEmpty() || durationSec < MIN_DURATION_SEC || bucketCount < 8) {
            return FloatArray(0)
        }
        val raw = FloatArray(bucketCount)
        var validCount = 0
        for (arr in segmentTimestamps) {
            for (tFloat in arr) {
                val t = tFloat.toDouble()
                if (t < 0.0 || t > durationSec) continue
                val idx = ((t / durationSec) * bucketCount).toInt().coerceIn(0, bucketCount - 1)
                raw[idx] += 1f
                validCount++
            }
        }
        if (validCount < MIN_ITEMS_FOR_CURVE) return FloatArray(0)
        return normalizeRawBuckets(raw)
    }

    internal fun normalizeRawBuckets(raw: FloatArray): FloatArray {
        val bucketCount = raw.size
        if (bucketCount < 8) return FloatArray(0)

        // 3-point weighted smoothing [0.25, 0.5, 0.25] for fluid Bilibili-style curve
        val smoothed = FloatArray(bucketCount)
        var maxVal = 0f
        for (i in 0 until bucketCount) {
            val left = raw[(i - 1).coerceAtLeast(0)]
            val mid = raw[i]
            val right = raw[(i + 1).coerceAtMost(bucketCount - 1)]
            val v = left * 0.25f + mid * 0.5f + right * 0.25f
            smoothed[i] = v
            if (v > maxVal) maxVal = v
        }
        if (maxVal <= 0f) return FloatArray(0)

        // Robust peak: p98 resists single-point outliers while maxVal*0.85 prevents sparse videos
        // (where <2% buckets are non-zero) from flattening all highlights to 1.0.
        val sorted = smoothed.sortedArray()
        val p98Index = (ceil(bucketCount * 0.98).toInt() - 1).coerceIn(0, bucketCount - 1)
        val p98 = sorted[p98Index]
        val peak = max(max(p98, maxVal * 0.85f), 1f)

        val out = FloatArray(bucketCount)
        for (i in 0 until bucketCount) {
            out[i] = (smoothed[i] / peak).coerceIn(0f, 1f)
        }
        return out
    }
}
