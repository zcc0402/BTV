package com.bililitetv.util

import com.bililitetv.model.PlayStreamInfo

/**
 * Shared short-lived LRU cache for pre-resolved play streams across MainActivity (focus-hover),
 * SearchActivity/SpaceActivity (focus-hover with cid resolution), DetailActivity (detail load),
 * and PlayerActivity (instant playback start).
 */
object StreamPrefetchCache {

    internal const val MAX_ENTRIES = 16
    const val DEFAULT_TTL_MS = 240_000L

    data class ResolvedEntry(
        val cid: Long,
        val info: PlayStreamInfo
    )

    private data class Entry(
        val bvid: String,
        val cid: Long,
        val qn: Int,
        val savedAtMs: Long,
        val info: PlayStreamInfo
    )

    private val cache = object : LinkedHashMap<String, Entry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    fun key(bvid: String, cid: Long, qn: Int): String = "$bvid:$cid:$qn"

    @Volatile
    var onStreamCached: ((PlayStreamInfo) -> Unit)? = null

    fun put(bvid: String, cid: Long, qn: Int, info: PlayStreamInfo, nowMs: Long = System.currentTimeMillis()) {
        if (bvid.isBlank() || cid <= 0L) return
        synchronized(this) {
            cache[key(bvid, cid, qn)] = Entry(bvid, cid, qn, nowMs, info)
        }
        runCatching { onStreamCached?.invoke(info) }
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
    fun containsFreshForBvid(bvid: String, qn: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (bvid.isBlank()) return false
        val iter = cache.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            if (e.bvid == bvid && e.qn == qn) {
                if (nowMs < e.savedAtMs || nowMs - e.savedAtMs > DEFAULT_TTL_MS) {
                    iter.remove()
                    continue
                }
                return true
            }
        }
        return false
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
    fun takeByBvid(bvid: String, qn: Int, nowMs: Long = System.currentTimeMillis()): ResolvedEntry? {
        if (bvid.isBlank()) return null
        val iter = cache.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next().value
            if (e.bvid == bvid && e.qn == qn) {
                iter.remove()
                if (nowMs >= e.savedAtMs && nowMs - e.savedAtMs <= DEFAULT_TTL_MS) {
                    return ResolvedEntry(cid = e.cid, info = e.info)
                }
            }
        }
        return null
    }

    @Synchronized
    fun size(): Int = cache.size

    @Synchronized
    fun clear() {
        cache.clear()
    }
}
