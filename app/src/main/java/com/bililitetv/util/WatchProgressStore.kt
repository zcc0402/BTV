package com.bililitetv.util

import java.util.LinkedHashMap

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
    private val map = object : LinkedHashMap<String, WatchProgress>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WatchProgress>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun record(bvid: String, positionMs: Long, durationMs: Long, forceFinished: Boolean = false) {
        if (bvid.isBlank()) return
        val posSec = (positionMs / 1000L).toInt().coerceAtLeast(0)
        val durSec = (durationMs / 1000L).toInt().coerceAtLeast(0)
        if (!forceFinished && posSec < 3) return

        val finished = forceFinished ||
            (durSec > 15 && posSec >= durSec - 10) ||
            (durSec > 20 && posSec.toFloat() / durSec.toFloat() >= 0.92f)

        map[bvid] = WatchProgress(
            progressSec = if (finished) -1 else posSec,
            durationSec = durSec,
            isFinished = finished
        )
    }

    @Synchronized
    fun get(bvid: String): WatchProgress? = if (bvid.isBlank()) null else map[bvid]

    @Synchronized
    fun size(): Int = map.size

    @Synchronized
    fun clear() {
        map.clear()
    }
}
