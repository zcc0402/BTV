package com.bililitetv.util

import com.bililitetv.BiliApp
import com.bililitetv.model.PlayStreamInfo
import com.bililitetv.model.VideoItem
import com.bililitetv.network.BiliApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Infinite channel-zapping queue with TTL-guarded next-stream prefetching
 * for TikTok / TV-channel style seamless switching.
 */
class TvChannelFeed {

    companion object {
        private const val PREFETCH_TTL_MS = 45 * 60 * 1000L // 45 min TTL for signed Bilibili CDN URLs

        internal fun shouldReusePrefetch(
            entryQn: Int,
            expectedQn: Int,
            fetchedAtMs: Long,
            nowMs: Long,
            ttlMs: Long = PREFETCH_TTL_MS
        ): Boolean {
            if (expectedQn > 0 && entryQn != expectedQn) return false
            val age = nowMs - fetchedAtMs
            return age in 0L..ttlMs
        }
    }

    private data class PrefetchedStream(val info: PlayStreamInfo, val qn: Int, val fetchedAtMs: Long)

    private val queue = mutableListOf<VideoItem>()
    private val seenBvids = HashSet<String>()
    private val prefetchedStreams = ConcurrentHashMap<String, PrefetchedStream>()
    private val prefetchedCids = ConcurrentHashMap<String, Long>()
    private val inFlightPrefetches = ConcurrentHashMap.newKeySet<String>()
    private val fetchMutex = Mutex()

    @Volatile
    private var seedGen: Long = 0L

    @Volatile
    var currentIndex: Int = 0
        private set

    private fun isPlayableVideo(item: VideoItem): Boolean =
        item.roomId == 0L &&
            item.seasonId == 0L &&
            item.bvid.isNotBlank() &&
            !item.bvid.startsWith("up_") &&
            !item.bvid.startsWith("cv", ignoreCase = true) &&
            !item.bvid.startsWith("opus_")

    @Synchronized
    fun seed(initialItems: List<VideoItem>, startIndex: Int = 0, shuffleAll: Boolean = false) {
        seedGen += 1L
        queue.clear()
        seenBvids.clear()
        prefetchedStreams.clear()
        prefetchedCids.clear()
        inFlightPrefetches.clear()

        // Resolve the target bvid BEFORE filtering out non-video items so startIndex never shifts.
        val requestedBvid = initialItems.getOrNull(startIndex)?.bvid.orEmpty()
        val playable = initialItems.filter(::isPlayableVideo)
        val ordered = when {
            playable.isEmpty() -> emptyList()
            shuffleAll -> playable.shuffled()
            else -> {
                val matchedIdx = if (requestedBvid.isNotBlank()) {
                    playable.indexOfFirst { it.bvid == requestedBvid }
                } else {
                    -1
                }
                val safeIdx = if (matchedIdx >= 0) matchedIdx else startIndex.coerceIn(0, playable.lastIndex)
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
    fun peekPrefetchTargets(lookahead: Int = 2): List<VideoItem> {
        if (lookahead <= 0 || queue.isEmpty()) return emptyList()
        val start = currentIndex + 1
        if (start >= queue.size) return emptyList()
        val endExclusive = (start + lookahead).coerceAtMost(queue.size)
        return queue.subList(start, endExclusive).toList()
    }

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

    @Synchronized
    fun snapshotWindow(backCount: Int = 2, forwardCount: Int = 10): Pair<List<VideoItem>, Int> {
        if (queue.isEmpty()) return emptyList<VideoItem>() to -1
        val start = (currentIndex - backCount).coerceAtLeast(0)
        val end = (currentIndex + forwardCount).coerceAtMost(queue.lastIndex)
        val window = queue.subList(start, end + 1).toList()
        return window to (currentIndex - start)
    }

    @Synchronized
    fun jumpToBvid(targetBvid: String): VideoItem? {
        val idx = queue.indexOfFirst { it.bvid == targetBvid }
        if (idx < 0) return null
        currentIndex = idx
        return queue[currentIndex]
    }

    fun takePrefetchedStream(bvid: String, expectedQn: Int = 0): PlayStreamInfo? {
        val entry = prefetchedStreams.remove(bvid) ?: return null
        if (!shouldReusePrefetch(entry.qn, expectedQn, entry.fetchedAtMs, System.currentTimeMillis())) return null
        return entry.info
    }

    fun getPrefetchedCid(bvid: String): Long = prefetchedCids[bvid] ?: 0L

    suspend fun ensureSeeded(biliApi: BiliApi): Boolean = withContext(Dispatchers.IO) {
        if (current() != null) return@withContext true
        fetchMutex.withLock {
            if (current() != null) return@withLock true
            val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
            val fresh = try {
                BiliApp.recommendEngine.filterFresh(
                    biliApi.fetchWebRecommendations(
                        freshIdx = idx,
                        freshIdx1h = idx1h,
                        fetchRow = BiliApp.recommendEngine.nextFetchRow(reset = true),
                        lastShowlist = BiliApp.recommendEngine.buildLastShowlistParam()
                    )
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emptyList()
            }
            seed(fresh, 0)
            current() != null
        }
    }

    suspend fun ensureBufferAndPrefetch(biliApi: BiliApi, preferredQn: Int) = withContext(Dispatchers.IO) {
        val mySeedGen = seedGen
        val initialTargets = peekPrefetchTargets(lookahead = 2)
        val initialBvids = initialTargets.map { it.bvid }.toSet()

        coroutineScope {
            val refillDeferred = async {
                if (remainingCount() < 4) {
                    fetchMutex.withLock {
                        if (remainingCount() < 4) {
                            val (idx, idx1h) = BiliApp.recommendEngine.nextFreshPair()
                            val more = try {
                                BiliApp.recommendEngine.filterFresh(
                                    biliApi.fetchWebRecommendations(
                                        freshIdx = idx,
                                        freshIdx1h = idx1h,
                                        fetchRow = BiliApp.recommendEngine.nextFetchRow(reset = false),
                                        lastShowlist = BiliApp.recommendEngine.buildLastShowlistParam()
                                    )
                                )
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                emptyList()
                            }
                            synchronized(this@TvChannelFeed) {
                                if (mySeedGen != seedGen) return@withLock false
                                for (item in more) {
                                    if (isPlayableVideo(item) && seenBvids.add(item.bvid)) {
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
                            true
                        } else {
                            false
                        }
                    }
                } else {
                    false
                }
            }

            prefetchTargets(biliApi, preferredQn, mySeedGen, initialTargets)
            val refilled = refillDeferred.await()
            if (refilled && mySeedGen == seedGen && initialTargets.size < 2) {
                val followUp = peekPrefetchTargets(lookahead = 2).filter { it.bvid !in initialBvids }
                if (followUp.isNotEmpty()) {
                    prefetchTargets(biliApi, preferredQn, mySeedGen, followUp)
                }
            }
        }
    }

    private suspend fun prefetchTargets(
        biliApi: BiliApi,
        preferredQn: Int,
        mySeedGen: Long,
        targets: List<VideoItem>
    ) = coroutineScope {
        targets.map { next ->
            async {
                if (mySeedGen != seedGen) return@async
                val existing = prefetchedStreams[next.bvid]
                if (existing != null && shouldReusePrefetch(existing.qn, preferredQn, existing.fetchedAtMs, System.currentTimeMillis())) {
                    return@async
                }
                if (!inFlightPrefetches.add(next.bvid)) {
                    return@async
                }
                try {
                    var cid = if (next.cid > 0L) next.cid else (prefetchedCids[next.bvid] ?: 0L)
                    if (cid <= 0L) {
                        cid = biliApi.fetchVideoDetail(next.bvid).cid
                    }
                    if (cid > 0L && mySeedGen == seedGen) {
                        if (prefetchedCids.size >= 8) {
                            prefetchedCids.keys.firstOrNull()?.let { prefetchedCids.remove(it) }
                        }
                        prefetchedCids[next.bvid] = cid
                        val info = biliApi.fetchPlayStream(next.bvid, cid, preferredQn)
                        if (mySeedGen == seedGen) {
                            if (prefetchedStreams.size >= 6) {
                                val oldestKey = prefetchedStreams.entries.minByOrNull { it.value.fetchedAtMs }?.key
                                if (oldestKey != null) prefetchedStreams.remove(oldestKey)
                            }
                            prefetchedStreams[next.bvid] = PrefetchedStream(info, preferredQn, System.currentTimeMillis())
                            BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                        }
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    Unit
                } finally {
                    inFlightPrefetches.remove(next.bvid)
                }
            }
        }.awaitAll()
    }
}
