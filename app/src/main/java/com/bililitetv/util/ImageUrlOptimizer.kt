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
        if (rawUrl.isEmpty()) return rawUrl
        val url = if (rawUrl[0] <= ' ' || rawUrl[rawUrl.length - 1] <= ' ') rawUrl.trim() else rawUrl
        if (url.isEmpty()) return url
        val isBiliCdn = url.contains("hdslb.com/", ignoreCase = true) ||
            url.contains("biliimg.com/", ignoreCase = true)
        if (!isBiliCdn) return url
        if (url.contains(".gif", ignoreCase = true) ||
            url.indexOf('@') >= 0 ||
            url.indexOf('?') >= 0 ||
            url.indexOf('#') >= 0
        ) return url
        return "$url$suffix"
    }
}
