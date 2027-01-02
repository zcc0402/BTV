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
        val keywords: List<String> = if (localKeywords.isEmpty() && cloudKeywords.isEmpty()) {
            emptyList()
        } else {
            val collected = ArrayList<String>(localKeywords.size + cloudKeywords.size)
            for (i in localKeywords.indices) {
                val kw = localKeywords[i]
                if (kw.isNotBlank()) collected.add(kw)
            }
            for (i in cloudKeywords.indices) {
                val kw = cloudKeywords[i]
                if (kw.isNotBlank()) collected.add(kw)
            }
            collected
        }

        val filtered = ArrayList<DanmakuItem>(items.size)
        for (i in items.indices) {
            val item = items[i]
            if (blockColorful && isColorful(item.color)) continue
            var blocked = false
            for (k in keywords.indices) {
                if (item.text.contains(keywords[k], ignoreCase = true)) {
                    blocked = true
                    break
                }
            }
            if (!blocked) filtered.add(item)
        }
        if (!mergeRepeats || filtered.size <= 1) return filtered

        var isSorted = true
        for (i in 1 until filtered.size) {
            if (filtered[i].timeSec < filtered[i - 1].timeSec) {
                isSorted = false
                break
            }
        }
        if (!isSorted) {
            filtered.sortBy { it.timeSec }
        }

        val result = ArrayList<DanmakuItem>(filtered.size)
        val recentIndexByText = HashMap<String, Int>()
        val counts = IntArray(filtered.size)

        for (i in filtered.indices) {
            val item = filtered[i]
            val key = item.text.trim().lowercase()
            val prevIdx = recentIndexByText[key]
            if (prevIdx != null && item.timeSec - result[prevIdx].timeSec <= REPEAT_WINDOW_SEC) {
                counts[prevIdx]++
            } else {
                val idx = result.size
                result.add(item)
                recentIndexByText[key] = idx
                counts[idx] = 1
            }
        }
        for (i in result.indices) {
            val c = counts[i]
            if (c > 1) {
                val base = result[i]
                result[i] = base.copy(text = "${base.text} ×$c")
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
        for (i in localKeywords.indices) {
            val kw = localKeywords[i]
            if (kw.isNotBlank() && item.text.contains(kw, ignoreCase = true)) return false
        }
        for (i in cloudKeywords.indices) {
            val kw = cloudKeywords[i]
            if (kw.isNotBlank() && item.text.contains(kw, ignoreCase = true)) return false
        }
        return true
    }

    private fun isColorful(color: Int): Boolean {
        val rgb = color and 0x00FFFFFF
        return rgb != (Color.WHITE and 0x00FFFFFF) && rgb != 0
    }
}

/**
 * Real-time live-room anti-spam filter with normalized sliding-window deduplication,
 * repeated-character flood blocking, lottery/check-in phrase filtering, and per-second rate cap.
 */
class LiveAntiSpamFilter {

    companion object {
        private const val MAX_TRACKED_KEYS = 256
        private const val STANDARD_WINDOW_MS = 6_000L
        private const val STRICT_WINDOW_MS = 12_000L
        private const val STRICT_MAX_PER_SEC = 3
        private val LOTTERY_SPAM_PHRASES = listOf(
            "天选时刻", "天选之子", "参与抽奖", "接好运", "欧皇附体", "求抽中", "拉低中奖率", "已关注"
        )
        private val EXACT_CHECKIN_SPAM = setOf(
            "打卡", "签到", "来了", "冒泡", "蹲", "dd", "1", "6", "66", "?", "？"
        )

        fun normalizeForSpam(raw: String): String {
            if (raw.isEmpty()) return ""
            val sb = StringBuilder(raw.length)
            var prev = '\u0000'
            var run = 0
            for (i in raw.indices) {
                val ch = raw[i]
                if (ch.isWhitespace() || isIgnoredPunct(ch)) continue
                val lower = ch.lowercaseChar()
                if (lower == prev) {
                    run++
                    if (run <= 2) sb.append(lower)
                } else {
                    prev = lower
                    run = 1
                    sb.append(lower)
                }
            }
            return sb.toString()
        }

        private fun isIgnoredPunct(ch: Char): Boolean = when (ch) {
            '!', '！', '?', '？', '.', ',', '，', '。', '~', '～',
            '·', '…', '_', '-', '+', '=', '(', ')', '（', '）',
            '[', ']', '【', '】' -> true
            else -> false
        }

        fun maxCharRunLength(raw: String): Int {
            var best = 0
            var cur = 0
            var prev = '\u0000'
            for (ch in raw) {
                if (ch.isWhitespace()) continue
                if (ch == prev) {
                    cur++
                } else {
                    prev = ch
                    cur = 1
                }
                if (cur > best) best = cur
            }
            return best
        }
    }

    private val recentByKey = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > MAX_TRACKED_KEYS
    }
    private val recentAcceptTimestamps = ArrayDeque<Long>()

    @Synchronized
    fun reset() {
        recentByKey.clear()
        recentAcceptTimestamps.clear()
    }

    @Synchronized
    fun shouldAllow(text: String, mode: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (mode <= 0) return true
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false

        val maxRun = maxCharRunLength(trimmed)
        if (mode == 1 && maxRun >= 8) return false
        if (mode >= 2 && maxRun >= 5) return false

        val norm = normalizeForSpam(trimmed)
        if (mode >= 2) {
            if (norm in EXACT_CHECKIN_SPAM) return false
            if (LOTTERY_SPAM_PHRASES.any { trimmed.contains(it, ignoreCase = true) }) return false
        }

        val windowMs = if (mode >= 2) STRICT_WINDOW_MS else STANDARD_WINDOW_MS
        val dedupKey = norm.ifEmpty { trimmed.lowercase() }
        val lastSeen = recentByKey[dedupKey]
        if (lastSeen != null && nowMs >= lastSeen && (nowMs - lastSeen) < windowMs) {
            return false
        }

        if (mode >= 2) {
            while (recentAcceptTimestamps.isNotEmpty()) {
                val delta = nowMs - recentAcceptTimestamps.first()
                if (delta >= 1_000L || delta < 0L) {
                    recentAcceptTimestamps.removeFirst()
                } else {
                    break
                }
            }
            if (recentAcceptTimestamps.size >= STRICT_MAX_PER_SEC) {
                return false
            }
            recentAcceptTimestamps.addLast(nowMs)
        }

        recentByKey[dedupKey] = nowMs
        return true
    }
}
