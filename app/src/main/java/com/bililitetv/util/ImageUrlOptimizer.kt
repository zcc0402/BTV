package com.bililitetv.util

/**
 * Appends Bilibili CDN WebP resize parameters so 4K TV lists don't decode full-res 4K covers
 * into small cards, saving bandwidth, RAM, and frame time.
 */
object ImageUrlOptimizer {

    fun forCardCover(url: String): String = appendBiliResize(url, "@480w_270h_1c.webp")

    fun forMiniCover(url: String): String = appendBiliResize(url, "@320w_180h_1c.webp")

    fun forAvatar(url: String): String = appendBiliResize(url, "@120w_120h_1c.webp")

    fun forCommentThumb(url: String): String = appendBiliResize(url, "@360w_360h_1c.webp")

    fun forReaderImage(url: String): String = appendBiliResize(url, "@960w_1l.webp")

    internal fun appendBiliResize(rawUrl: String, suffix: String): String {
        val url = rawUrl.trim()
        if (url.isBlank()) return url
        val lower = url.lowercase()
        val isBiliCdn = lower.contains("hdslb.com/") || lower.contains("biliimg.com/")
        if (!isBiliCdn) return url
        if (lower.contains(".gif") || url.contains("@") || url.contains("?") || url.contains("#")) return url
        return "$url$suffix"
    }
}
