package com.bililitetv.util

import com.bililitetv.data.AuthStorage
import com.bililitetv.model.VideoItem

/**
 * Manages personalized recommendation feed quality:
 * - Continuous fresh_idx / 1-hour rolling fresh_idx_1h counters
 * - Local seen/watched BV deduplication (bounded LRU)
 * - Disliked video & blocked UP negative feedback filtering
 */
class RecommendFeedEngine(private val authStorage: AuthStorage) {

    private val seenBvids = LinkedHashSet<String>()
    private val recentShowlistAids = ArrayDeque<Long>()
    private val maxSeenSize = 500
    private val maxShowlistSize = 24
    private var fetchRowCounter = 0

    @Synchronized
    fun nextFetchRow(reset: Boolean): Int {
        fetchRowCounter = if (reset) 1 else (fetchRowCounter + 1).coerceAtLeast(1)
        return fetchRowCounter
    }

    @Synchronized
    fun buildLastShowlistParam(): String = formatLastShowlist(recentShowlistAids)

    companion object {
        fun formatLastShowlist(aids: Collection<Long>, limit: Int = 24): String {
            if (aids.isEmpty() || limit <= 0) return ""
            val deduped = LinkedHashSet<Long>()
            for (aid in aids) {
                if (aid > 0L) {
                    deduped.remove(aid)
                    deduped.add(aid)
                }
            }
            val list = deduped.toList()
            val tail = if (list.size > limit) list.subList(list.size - limit, list.size) else list
            return tail.joinToString(",") { "av_$it" }
        }
    }

    @Synchronized
    fun nextFreshPair(): Pair<Int, Int> {
        val now = System.currentTimeMillis()
        val idx = authStorage.recommendFreshIdx + 1
        val hourWindowStart = authStorage.recommendHourWindowMs
        val resetWindow = (now - hourWindowStart) > 3_600_000L
        val nextWindowMs = if (resetWindow) now else hourWindowStart
        val idx1h = if (resetWindow) 1 else authStorage.recommendFreshIdx1h + 1
        authStorage.updateRecommendFreshCounters(idx, idx1h, nextWindowMs)
        return idx to idx1h
    }

    @Synchronized
    fun markWatched(bvid: String) {
        if (bvid.isBlank()) return
        rememberSeen(bvid)
    }

    @Synchronized
    fun dislikeVideo(bvid: String) {
        if (bvid.isBlank()) return
        authStorage.addDislikedBvid(bvid)
        rememberSeen(bvid)
    }

    fun blockUp(mid: Long, name: String) {
        if (mid <= 0L) return
        authStorage.addBlockedUp(mid, name)
    }

    @Synchronized
    fun filterFresh(raw: List<VideoItem>): List<VideoItem> {
        val disliked = authStorage.getDislikedBvids()
        val blockedUps = authStorage.getBlockedUpMids()

        val allowed = raw.filter { item ->
            item.bvid.isNotBlank() &&
                item.bvid !in disliked &&
                (item.upMid <= 0L || item.upMid !in blockedUps)
        }
        for (item in raw) {
            if (item.aid > 0L) rememberShownAid(item.aid)
        }
        val unseen = allowed.filter { item ->
            item.bvid !in seenBvids && WatchProgressStore.get(item.bvid)?.isFinished != true
        }
        val chosen = if (unseen.size >= 4) unseen else allowed
        for (item in chosen) rememberSeen(item.bvid)
        return chosen
    }

    @Synchronized
    fun clearSeenSession() {
        seenBvids.clear()
    }

    private fun rememberShownAid(aid: Long) {
        recentShowlistAids.remove(aid)
        recentShowlistAids.addLast(aid)
        while (recentShowlistAids.size > maxShowlistSize) {
            recentShowlistAids.removeFirst()
        }
    }

    private fun rememberSeen(bvid: String) {
        seenBvids.remove(bvid)
        seenBvids.add(bvid)
        if (seenBvids.size > maxSeenSize) {
            val it = seenBvids.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }
}
