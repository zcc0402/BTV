package com.bililitetv.util

import android.graphics.Color
import com.bililitetv.model.DanmakuItem

/**
 * Single-responsibility danmaku filter and 5-second sliding-window repeat merger.
 */
object DanmakuFilter {

    private const val REPEAT_WINDOW_SEC = 5.0

    fun filterAndMerge(
        items: List<DanmakuItem>,
        localKeywords: List<String>,
        cloudKeywords: List<String>,
        blockColorful: Boolean,
        mergeRepeats: Boolean
    ): List<DanmakuItem> {
        val keywords = (localKeywords + cloudKeywords).filter { it.isNotBlank() }
        val filtered = items.filter { item ->
            if (blockColorful && isColorful(item.color)) return@filter false
            keywords.none { kw -> item.text.contains(kw, ignoreCase = true) }
        }
        if (!mergeRepeats || filtered.size <= 1) return filtered

        val sorted = filtered.sortedBy { it.timeSec }
        val result = ArrayList<DanmakuItem>(sorted.size)
        val recentIndexByText = HashMap<String, Int>()
        val recentCountByIndex = HashMap<Int, Int>()
        val recentBaseTextByIndex = HashMap<Int, String>()

        for (item in sorted) {
            val key = item.text.trim().lowercase()
            val prevIdx = recentIndexByText[key]
            if (prevIdx != null && item.timeSec - result[prevIdx].timeSec <= REPEAT_WINDOW_SEC) {
                val nextCount = (recentCountByIndex[prevIdx] ?: 1) + 1
                recentCountByIndex[prevIdx] = nextCount
                val base = result[prevIdx]
                val originalText = recentBaseTextByIndex[prevIdx] ?: base.text
                result[prevIdx] = base.copy(text = "$originalText ×$nextCount")
            } else {
                val idx = result.size
                result.add(item)
                recentIndexByText[key] = idx
                recentCountByIndex[idx] = 1
                recentBaseTextByIndex[idx] = item.text
            }
        }
        return result
    }

    fun shouldAllowLive(
        item: DanmakuItem,
        localKeywords: List<String>,
        cloudKeywords: List<String>,
        blockColorful: Boolean
    ): Boolean {
        if (blockColorful && isColorful(item.color)) return false
        val all = localKeywords + cloudKeywords
        return all.none { kw -> kw.isNotBlank() && item.text.contains(kw, ignoreCase = true) }
    }

    private fun isColorful(color: Int): Boolean {
        val rgb = color and 0x00FFFFFF
        return rgb != (Color.WHITE and 0x00FFFFFF) && rgb != 0
    }
}
