package com.bililitetv.util

import com.bililitetv.BiliApp
import com.bililitetv.model.PlayStreamInfo
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Infinite channel-zapping queue with background next-stream prefetching
 * for TikTok / TV-channel style seamless switching.
 */
class TvChannelFeed {

    private val queue = mutableListOf<VideoItem>()
    private val seenBvids = HashSet<String>()
    private val prefetchedStreams = ConcurrentHashMap<String, PlayStreamInfo>()
    private val prefetchedCids = ConcurrentHashMap<String, Long>()
    private val fetchMutex = Mutex()

    @Volatile
    var currentIndex: Int = 0
        private set

    @Synchronized
    fun seed(initialItems: List<VideoItem>, startIndex: Int = 0, shuffleAll: Boolean = false) {
        queue.clear()
        seenBvids.clear()
        prefetchedStreams.clear()
        prefetchedCids.clear()
        val playable = initialItems.filter { it.roomId == 0L && it.seasonId == 0L && it.bvid.isNotBlank() && !it.bvid.startsWith("up_") }
        val ordered = when {
            playable.isEmpty() -> emptyList()
            shuffleAll -> playable.shuffled()
            else -> {
                val safeIdx = startIndex.coerceIn(0, playable.lastIndex)
                val first = playable[safeIdx]
                val rest = playable.filterIndexed { i, _ -> i != safeIdx }.shuffled()
                listOf(first) + rest
            }
        }
        for (item in ordered) {
            if (seenBvids.add(item.bvid)) queue.add(item)
        }
        currentIndex = 0
    }

    @Synchronized
    fun current(): VideoItem? = queue.getOrNull(currentIndex)

    @Synchronized
    fun peekNext(): VideoItem? = queue.getOrNull(currentIndex + 1)

    @Synchronized
    fun channelNumber(): Int = currentIndex + 1

    @Synchronized
    fun remainingCount(): Int = (queue.size - 1 - currentIndex).coerceAtLeast(0)

    @Synchronized
    fun step(delta: Int): VideoItem? {
        if (queue.isEmpty()) return null
        val target = currentIndex + delta
        if (target < 0 || target >= queue.size) return null
        currentIndex = target
        return queue[currentIndex]
    }

    fun takePrefetchedStream(bvid: String): PlayStreamInfo? = prefetchedStreams.remove(bvid)

    fun getPrefetchedCid(bvid: String): Long = prefetchedCids[bvid] ?: 0L

    suspend fun ensureSeeded(biliApi: BiliApi): Boolean = withContext(Dispatchers.IO) {
        if (current() != null) return@withContext true
        val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
        val fresh = runCatching { BiliApp.recommendEngine.filterFresh(biliApi.fetchWebRecommendations(idx, idx1h)) }.getOrDefault(emptyList())
        seed(fresh, 0)
        current() != null
    }

    suspend fun ensureBufferAndPrefetch(biliApi: BiliApi, preferredQn: Int) = withContext(Dispatchers.IO) {
        if (remainingCount() < 4) {
            fetchMutex.withLock {
                if (remainingCount() < 4) {
                    val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
                    val more = runCatching { BiliApp.recommendEngine.filterFresh(biliApi.fetchWebRecommendations(idx, idx1h)) }.getOrDefault(emptyList())
                    synchronized(this@TvChannelFeed) {
                        for (item in more) {
                            if (item.roomId == 0L && item.seasonId == 0L && item.bvid.isNotBlank() && !item.bvid.startsWith("up_") && seenBvids.add(item.bvid)) {
                                queue.add(item)
                            }
                        }
                        if (queue.size > 200 && currentIndex > 60) {
                            val trim = currentIndex - 40
                            repeat(trim) {
                                val removed = queue.removeAt(0)
                                seenBvids.remove(removed.bvid)
                            }
                            currentIndex -= trim
                        }
                    }
                }
            }
        }
        val next = peekNext() ?: return@withContext
        if (prefetchedStreams.containsKey(next.bvid)) return@withContext
        runCatching {
            var cid = next.cid
            if (cid <= 0L) {
                cid = biliApi.fetchVideoDetail(next.bvid).cid
            }
            if (cid > 0L) {
                if (prefetchedCids.size > 6) prefetchedCids.clear()
                if (prefetchedStreams.size > 4) prefetchedStreams.clear()
                prefetchedCids[next.bvid] = cid
                val info = biliApi.fetchPlayStream(next.bvid, cid, preferredQn)
                prefetchedStreams[next.bvid] = info
            }
        }
    }
}
