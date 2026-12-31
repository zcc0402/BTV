package com.bililitetv.util

sealed class SearchDirectTarget {
    data class Video(val bvid: String, val startSec: Int = 0) : SearchDirectTarget()
    data class Article(val cvId: String) : SearchDirectTarget()
    data class Dynamic(val opusId: String) : SearchDirectTarget()
    data class LiveRoom(val roomId: Long) : SearchDirectTarget()
    data class UpSpace(val mid: Long) : SearchDirectTarget()
}

/**
 * First-principles input forgiveness for TV search & phone QR paste:
 * extracts canonical Bilibili targets (BV video with optional ?t= timestamp,
 * live room, cv article, opus dynamic, or UP space) from raw URLs or share text.
 */
object SearchInputResolver {

    private val BARE_BVID_REGEX = Regex("^BV([0-9A-Za-z]{10})$", RegexOption.IGNORE_CASE)
    private val BARE_CV_REGEX = Regex("^cv(\\d+)$", RegexOption.IGNORE_CASE)
    private val URL_BVID_REGEX = Regex(
        """(?:bilibili\.com/video/|b23\.tv/)(BV[0-9A-Za-z]{10})(?:[^\s]*?[?&]t=(\d+))?""",
        RegexOption.IGNORE_CASE
    )
    private val URL_LIVE_REGEX = Regex("""live\.bilibili\.com/(?:h5/)?(\d+)""", RegexOption.IGNORE_CASE)
    private val URL_ARTICLE_REGEX = Regex("""bilibili\.com/read/(cv\d+)""", RegexOption.IGNORE_CASE)
    private val URL_OPUS_REGEX = Regex("""(?:(?:www\.)?bilibili\.com/opus|t\.bilibili\.com)/(\d+)""", RegexOption.IGNORE_CASE)
    private val URL_SPACE_REGEX = Regex("""space\.bilibili\.com/(\d+)""", RegexOption.IGNORE_CASE)

    fun resolve(rawInput: String): SearchDirectTarget? {
        val text = rawInput.trim()
        if (text.isBlank()) return null

        BARE_BVID_REGEX.matchEntire(text)?.let { m ->
            return SearchDirectTarget.Video("BV${m.groupValues[1]}")
        }
        BARE_CV_REGEX.matchEntire(text)?.let { m ->
            return SearchDirectTarget.Article("cv${m.groupValues[1]}")
        }
        URL_BVID_REGEX.find(text)?.let { m ->
            val rawBv = m.groupValues[1]
            val normalizedBv = "BV${rawBv.substring(2)}"
            val startSec = m.groupValues[2].toIntOrNull()?.coerceAtLeast(0) ?: 0
            return SearchDirectTarget.Video(normalizedBv, startSec)
        }
        URL_LIVE_REGEX.find(text)?.let { m ->
            val roomId = m.groupValues[1].toLongOrNull() ?: 0L
            if (roomId > 0L) return SearchDirectTarget.LiveRoom(roomId)
        }
        URL_ARTICLE_REGEX.find(text)?.let { m ->
            return SearchDirectTarget.Article(m.groupValues[1].lowercase())
        }
        URL_OPUS_REGEX.find(text)?.let { m ->
            return SearchDirectTarget.Dynamic(m.groupValues[1])
        }
        URL_SPACE_REGEX.find(text)?.let { m ->
            val mid = m.groupValues[1].toLongOrNull() ?: 0L
            if (mid > 0L) return SearchDirectTarget.UpSpace(mid)
        }
        return null
    }
}
