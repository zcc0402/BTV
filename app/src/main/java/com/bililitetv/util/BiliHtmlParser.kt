package com.bililitetv.util

/**
 * Pure Kotlin HTML/JSON extraction utilities for Bilibili articles & Opus pages.
 */
object BiliHtmlParser {

    fun extractBalancedJsonObject(html: String, marker: String): String? {
        val markerIdx = html.indexOf(marker)
        if (markerIdx < 0) return null
        val start = html.indexOf('{', markerIdx + marker.length)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        val limit = (start + 2_000_000).coerceAtMost(html.length)
        for (i in start until limit) {
            val ch = html[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch.code == 92) {
                    escaped = true
                } else if (ch.code == 34) {
                    inString = false
                }
            } else {
                when {
                    ch.code == 34 -> inString = true
                    ch == '{' -> depth += 1
                    ch == '}' -> {
                        depth -= 1
                        if (depth == 0) return html.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    fun unescapeHtml(raw: String): String {
        var s = raw
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
        s = Regex("&#(\\d+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return s
    }
}
