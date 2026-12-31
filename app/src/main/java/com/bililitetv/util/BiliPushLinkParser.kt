package com.bililitetv.util

/**
 * Parses text pushed from the LAN QR mobile page (Bilibili share text, video URLs,
 * BV IDs, live room URLs, cv article IDs, or plain search keywords).
 */
object BiliPushLinkParser {

    sealed class PushTarget {
        data class Video(val bvid: String) : PushTarget()
        data class LiveRoom(val roomId: Long) : PushTarget()
        data class Article(val cvId: String) : PushTarget()
        data class SearchQuery(val query: String) : PushTarget()
    }

    private val BVID_REGEX = Regex("""(?<![0-9A-Za-z])(BV1[0-9A-Za-z]{9})(?![0-9A-Za-z])""", RegexOption.IGNORE_CASE)
    private val LIVE_URL_REGEX = Regex("""live\.bilibili\.com/(?:h5/)?(\d{2,12})""", RegexOption.IGNORE_CASE)
    private val LIVE_PREFIX_REGEX = Regex("""^(?:live|直播)[:：\s]+(\d{2,12})$""", RegexOption.IGNORE_CASE)
    private val CV_REGEX = Regex("""\b(cv\d{3,12})\b""", RegexOption.IGNORE_CASE)

    fun parse(rawInput: String): PushTarget {
        val text = rawInput.trim()
        if (text.isBlank()) return PushTarget.SearchQuery("")

        BVID_REGEX.find(text)?.groupValues?.getOrNull(1)?.let { bvid ->
            return PushTarget.Video("BV${bvid.substring(2)}")
        }
        LIVE_URL_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { roomId ->
            if (roomId > 0L) return PushTarget.LiveRoom(roomId)
        }
        LIVE_PREFIX_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { roomId ->
            if (roomId > 0L) return PushTarget.LiveRoom(roomId)
        }
        CV_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase()?.let { cv ->
            return PushTarget.Article(cv)
        }
        return PushTarget.SearchQuery(text)
    }
}
