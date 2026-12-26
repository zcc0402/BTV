package com.bililitetv.util

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory watch progress cache updated immediately by PlayerActivity so Home, Search, Space,
 * and Detail video cards reflect watched progress and "已看完" badges on resume without refetching.
 */
object WatchProgressStore {

    data class WatchProgress(
        val progressSec: Int,
        val durationSec: Int,
        val isFinished: Boolean
    )

    private const val MAX_ENTRIES = 600
    private val map = ConcurrentHashMap<String, WatchProgress>()

    fun record(bvid: String, positionMs: Long, durationMs: Long, forceFinished: Boolean = false) {
        if (bvid.isBlank()) return
        val posSec = (positionMs / 1000L).toInt().coerceAtLeast(0)
        val durSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        if (!forceFinished && posSec < 3) return

        val finished = forceFinished ||
            (durSec > 15 && posSec >= durSec - 10) ||
            (durSec > 20 && posSec.toFloat() / durSec.toFloat() >= 0.92f)

        if (map.size >= MAX_ENTRIES && !map.containsKey(bvid)) {
            val firstKey = map.keys.firstOrNull()
            if (firstKey != null) map.remove(firstKey)
        }
        map[bvid] = WatchProgress(
            progressSec = if (finished) -1 else posSec,
            durationSec = durSec,
            isFinished = finished
        )
    }

    fun get(bvid: String): WatchProgress? = if (bvid.isBlank()) null else map[bvid]

    fun clear() {
        map.clear()
    }
}
