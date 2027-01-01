package com.bililitetv.ui.player

import com.bililitetv.model.DanmakuItem
import com.bililitetv.network.BiliApi
import com.bililitetv.util.DanmakuFilter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Owns segmented danmaku loading, generation-guarded cancellation, background filtering/sorting,
 * and memory-bounded retention (15,000 items max) for long 4K videos.
 */
class PlayerDanmakuCoordinator(
    private val scope: CoroutineScope,
    private val biliApi: BiliApi
) {
    companion object {
        private const val MAX_LOADED_DANMAKU = 15_000
    }

    private val loadedSegs = HashSet<Int>()
    private val inFlightSegs = HashSet<Int>()
    private val allLoaded = mutableListOf<DanmakuItem>()
    private val activeJobs = CopyOnWriteArraySet<Job>()
    private val mergeMutex = Mutex()
    private var currentGen: Long = 0L
    private var hasAppliedFirstSegment: Boolean = false

    fun reset(newGen: Long) {
        currentGen = newGen
        hasAppliedFirstSegment = false
        activeJobs.forEach { it.cancel() }
        activeJobs.clear()
        loadedSegs.clear()
        inFlightSegs.clear()
        allLoaded.clear()
    }

    fun cancelAll() {
        currentGen += 1L
        activeJobs.forEach { it.cancel() }
        activeJobs.clear()
        inFlightSegs.clear()
    }

    fun isSegmentLoaded(segIndex: Int): Boolean =
        loadedSegs.contains(segIndex) || inFlightSegs.contains(segIndex)

    fun ensureSegmentLoaded(
        sessionGen: Long,
        aid: Long,
        cid: Long,
        segIndex: Int,
        localKeywords: List<String>,
        cloudKeywords: List<String>,
        blockColorful: Boolean,
        mergeRepeats: Boolean,
        currentPosSecProvider: () -> Double,
        onRawSegmentTimestamps: ((segIndex: Int, timestampsSec: FloatArray) -> Unit)? = null,
        onApplied: (items: List<DanmakuItem>, isFirstSegment: Boolean, posSec: Double) -> Unit
    ) {
        if (sessionGen != currentGen || cid <= 0L || segIndex < 1) return
        if (loadedSegs.contains(segIndex) || !inFlightSegs.add(segIndex)) return
        val job = scope.launch {
            try {
                val rawSeg = try {
                    biliApi.fetchSegmentedDanmaku(aid, cid, segIndex)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@launch
                }
                if (sessionGen != currentGen) return@launch
                loadedSegs.add(segIndex)
                if (onRawSegmentTimestamps != null && rawSeg.isNotEmpty()) {
                    val rawTimestamps = FloatArray(rawSeg.size) { idx -> rawSeg[idx].timeSec.toFloat() }
                    onRawSegmentTimestamps(segIndex, rawTimestamps)
                }
                val segItems = withContext(Dispatchers.Default) {
                    DanmakuFilter.filterAndMerge(
                        items = rawSeg,
                        localKeywords = localKeywords,
                        cloudKeywords = cloudKeywords,
                        blockColorful = blockColorful,
                        mergeRepeats = mergeRepeats
                    )
                }
                if (sessionGen != currentGen || segItems.isEmpty()) return@launch
                mergeMutex.withLock {
                    if (sessionGen != currentGen) return@withLock
                    val baseSnapshot = allLoaded.toList()
                    val mergedSorted = withContext(Dispatchers.Default) {
                        val combined = ArrayList<DanmakuItem>(baseSnapshot.size + segItems.size)
                        combined.addAll(baseSnapshot)
                        combined.addAll(segItems)
                        combined.sortBy { it.timeSec }
                        if (combined.size > MAX_LOADED_DANMAKU) {
                            combined.subList(combined.size - MAX_LOADED_DANMAKU, combined.size).toList()
                        } else {
                            combined
                        }
                    }
                    if (sessionGen != currentGen) return@withLock
                    allLoaded.clear()
                    allLoaded.addAll(mergedSorted)
                    val isFirst = !hasAppliedFirstSegment
                    hasAppliedFirstSegment = true
                    onApplied(mergedSorted, isFirst, currentPosSecProvider())
                }
            } finally {
                if (sessionGen == currentGen) {
                    inFlightSegs.remove(segIndex)
                }
            }
        }
        activeJobs.add(job)
        job.invokeOnCompletion { activeJobs.remove(job) }
    }
}
