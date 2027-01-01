package com.bililitetv.util

import com.bililitetv.model.PlayStreamInfo

/**
 * Shared short-lived LRU cache for pre-resolved play streams across MainActivity (focus-hover),
 * DetailActivity (detail load), and PlayerActivity (instant playback start).
 */
object StreamPrefetchCache {

    private const val MAX_ENTRIES = 8
    const val DEFAULT_TTL_MS = 240_000L

    private data class Entry(
        val savedAtMs: Long,
        val info: PlayStreamInfo
    )

    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    fun key(bvid: String, cid: Long, qn: Int): String = "$bvid:$cid:$qn"

    @Synchronized
    fun put(bvid: String, cid: Long, qn: Int, info: PlayStreamInfo, nowMs: Long = System.currentTimeMillis()) {
        if (bvid.isBlank() || cid <= 0L) return
        cache[key(bvid, cid, qn)] = Entry(nowMs, info)
    }

    @Synchronized
    fun containsFresh(bvid: String, cid: Long, qn: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        val k = key(bvid, cid, qn)
        val entry = cache[k] ?: return false
        if (nowMs < entry.savedAtMs || nowMs - entry.savedAtMs > DEFAULT_TTL_MS) {
            cache.remove(k)
            return false
        }
        return true
    }

    @Synchronized
    fun takeByKey(key: String, nowMs: Long = System.currentTimeMillis()): PlayStreamInfo? {
        val entry = cache.remove(key) ?: return null
        return if (nowMs >= entry.savedAtMs && nowMs - entry.savedAtMs <= DEFAULT_TTL_MS) {
            entry.info
        } else {
            null
        }
    }

    @Synchronized
    fun take(bvid: String, cid: Long, qn: Int, nowMs: Long = System.currentTimeMillis()): PlayStreamInfo? =
        takeByKey(key(bvid, cid, qn), nowMs)

    @Synchronized
    fun size(): Int = cache.size

    @Synchronized
    fun clear() {
        cache.clear()
    }
}
