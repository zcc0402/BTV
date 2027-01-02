package com.bililitetv.util

import com.bililitetv.model.LiveStreamInfo

/**
 * Process-wide short-TTL LRU cache of prefetched Bilibili live stream info so hovering
 * on a live room card in MainActivity/SearchActivity or watching adjacent channels in
 * LivePlayerActivity delivers near-0ms stream resolution on room open/switch.
 */
object LiveStreamPrefetchCache {
    const val DEFAULT_TTL_MS = 90_000L
    internal const val MAX_ENTRIES = 16

    @Volatile
    var onLiveStreamCached: ((LiveStreamInfo) -> Unit)? = null

    private data class Entry(
        val info: LiveStreamInfo,
        val cachedAtMs: Long
    )

    private val lock = Any()
    private val map = LinkedHashMap<String, Entry>(32, 0.75f, true)

    private fun keyOf(roomId: Long, qn: Int): String = "$roomId:$qn"

    fun put(roomId: Long, qn: Int, info: LiveStreamInfo, nowMs: Long = System.currentTimeMillis()) {
        if (roomId <= 0L || info.liveStatus == 0) return
        val hasUrl = info.url.isNotBlank() || info.urls.any { it.isNotBlank() }
        if (!hasUrl) return
        val key = keyOf(roomId, qn)
        synchronized(lock) {
            map[key] = Entry(info, nowMs)
            while (map.size > MAX_ENTRIES) {
                val oldestKey = map.entries.firstOrNull()?.key ?: break
                map.remove(oldestKey)
            }
        }
        onLiveStreamCached?.invoke(info)
    }

    fun containsFresh(
        roomId: Long,
        qn: Int,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS
    ): Boolean {
        if (roomId <= 0L) return false
        val key = keyOf(roomId, qn)
        synchronized(lock) {
            val e = map[key] ?: return false
            if (nowMs - e.cachedAtMs > ttlMs) {
                map.remove(key)
                return false
            }
            return true
        }
    }

    fun take(
        roomId: Long,
        qn: Int,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS
    ): LiveStreamInfo? {
        if (roomId <= 0L) return null
        val key = keyOf(roomId, qn)
        synchronized(lock) {
            val e = map.remove(key) ?: return null
            return if (nowMs - e.cachedAtMs <= ttlMs) e.info else null
        }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
        }
    }
}
