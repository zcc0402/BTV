package com.bililitetv.util

import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import org.json.JSONObject

/**
 * Extracts structured & inline Bilibili comment links:
 * - Video (BV / av / bilibili.com/video/...) with uppercase BV normalization & ?t= preservation
 * - Timestamp seek (03:45 / 1:12:30)
 * - Space (space.bilibili.com/mid)
 * - Live room (live.bilibili.com/roomId)
 * - Article (cv12345 / bilibili.com/read/cv...)
 * - Dynamic / Opus (t.bilibili.com/... / bilibili.com/opus/...)
 * - Short / external URLs & content.jump_url entries (b23.tv, https://...)
 */
object CommentLinkParser {

    private val bvRegex = Regex("""(?i)(?<![A-Za-z0-9])(BV[0-9A-Za-z]{10})(?![A-Za-z0-9])""")
    private val cvRegex = Regex("""(?i)(?<![A-Za-z0-9])cv(\d{4,12})(?![A-Za-z0-9])""")
    private val spaceRegex = Regex("""https?://space\.bilibili\.com/(\d+)""")
    private val liveRegex = Regex("""https?://live\.bilibili\.com/(\d+)""")
    private val opusRegex = Regex("""https?://(?:www\.bilibili\.com/opus|t\.bilibili\.com)/(\d+)""")
    private val urlRegex = Regex("""https?://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""")
    private val timeRegex = Regex("""(?<!\d)(\d{1,2}):([0-5]\d)(?::([0-5]\d))?(?!\d)""")
    private val urlTimeParamRegex = Regex("""[?&]t=(\d+)""")

    private fun normalizeBv(rawBv: String): String =
        if (rawBv.length >= 2) "BV" + rawBv.substring(2) else rawBv

    fun parse(message: String, jumpUrlObj: JSONObject? = null): List<CommentLink> {
        val hasJumpUrl = jumpUrlObj != null && jumpUrlObj.length() > 0
        val hasUrl = message.contains("://")
        val hasBv = message.contains("bv", ignoreCase = true)
        val hasCv = message.contains("cv", ignoreCase = true)
        val hasColon = message.indexOf(':') >= 0
        if (!hasJumpUrl && !hasUrl && !hasBv && !hasCv && !hasColon) {
            return emptyList()
        }
        
        val result = mutableListOf<CommentLink>()
        val seen = HashSet<String>()

        fun addUnique(link: CommentLink) {
            if (result.size >= 6) return
            val key = "${link.type}:${link.target.ifBlank { link.url }}"
            if (seen.add(key)) result.add(link)
        }

        // 1. Parse Bilibili structured content.jump_url map first (richest titles)
        if (hasJumpUrl && jumpUrlObj != null) {
            val keys = jumpUrlObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val meta = jumpUrlObj.optJSONObject(rawKey) ?: continue
                val title = meta.optString("title").trim()
                val rawUrl = rawKey.trim()
                classifyRaw(rawUrl, title)?.let { addUnique(it) }
            }
        }

        // 2. Parse inline URLs in message text
        if (hasUrl) urlRegex.findAll(message).forEach { m ->
            val rawUrl = m.value.trimEnd('.', ',', ';', ')', ']', '}', '!', '?')
            classifyRaw(rawUrl, "")?.let { addUnique(it) }
        }

        // 3. Parse bare BV IDs (e.g. "看这个 BV1xx411c7mD")
        if (hasBv) bvRegex.findAll(message).forEach { m ->
            val bv = normalizeBv(m.groupValues[1])
            addUnique(
                CommentLink(
                    type = CommentLinkType.VIDEO,
                    label = "稿件 · $bv",
                    target = bv,
                    url = "https://www.bilibili.com/video/$bv"
                )
            )
        }

        // 4. Parse bare cv article IDs (e.g. "cv29481022")
        if (hasCv) cvRegex.findAll(message).forEach { m ->
            val cvId = m.groupValues[1]
            addUnique(
                CommentLink(
                    type = CommentLinkType.ARTICLE,
                    label = "专栏 · cv$cvId",
                    target = cvId,
                    url = "https://www.bilibili.com/read/cv$cvId"
                )
            )
        }

        // 5. Parse timestamps (03:45 or 1:02:10) for instant player seek
        if (hasColon) timeRegex.findAll(message).forEach { m ->
            val g1 = m.groupValues[1].toIntOrNull() ?: return@forEach
            val g2 = m.groupValues[2].toIntOrNull() ?: return@forEach
            val g3 = m.groupValues[3].toIntOrNull()
            val sec = if (g3 != null) g1 * 3600 + g2 * 60 + g3 else g1 * 60 + g2
            if (sec in 1..43200) {
                addUnique(
                    CommentLink(
                        type = CommentLinkType.TIMESTAMP,
                        label = "空降 ${m.value}",
                        target = sec.toString()
                    )
                )
            }
        }

        return result
    }

    private fun classifyRaw(raw: String, titleHint: String): CommentLink? {
        if (raw.isBlank()) return null
        val shortTitle = titleHint.take(14)

        bvRegex.find(raw)?.let { m ->
            val bv = normalizeBv(m.groupValues[1])
            val tSec = urlTimeParamRegex.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val fullUrl = if (tSec != null && tSec > 0) {
                "https://www.bilibili.com/video/$bv?t=$tSec"
            } else {
                "https://www.bilibili.com/video/$bv"
            }
            val label = if (shortTitle.isNotBlank()) "稿件 · $shortTitle" else "稿件 · $bv"
            return CommentLink(CommentLinkType.VIDEO, label, bv, fullUrl)
        }
        spaceRegex.find(raw)?.let { m ->
            val mid = m.groupValues[1]
            val label = if (shortTitle.isNotBlank()) "主页 · $shortTitle" else "UP 主空间"
            return CommentLink(CommentLinkType.SPACE, label, mid, "https://space.bilibili.com/$mid")
        }
        liveRegex.find(raw)?.let { m ->
            val rid = m.groupValues[1]
            val label = if (shortTitle.isNotBlank()) "直播 · $shortTitle" else "直播间 $rid"
            return CommentLink(CommentLinkType.LIVE, label, rid, "https://live.bilibili.com/$rid")
        }
        cvRegex.find(raw)?.let { m ->
            val cvId = m.groupValues[1]
            val label = if (shortTitle.isNotBlank()) "专栏 · $shortTitle" else "专栏 · cv$cvId"
            return CommentLink(CommentLinkType.ARTICLE, label, cvId, "https://www.bilibili.com/read/cv$cvId")
        }
        opusRegex.find(raw)?.let { m ->
            val id = m.groupValues[1]
            val label = if (shortTitle.isNotBlank()) "动态 · $shortTitle" else "动态文章"
            return CommentLink(CommentLinkType.DYNAMIC, label, id, "https://www.bilibili.com/opus/$id")
        }
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val host = runCatching { java.net.URI(raw).host.orEmpty().removePrefix("www.") }.getOrDefault("")
            val label = when {
                shortTitle.isNotBlank() -> "链接 · $shortTitle"
                host.isNotBlank() -> "网页 · $host"
                else -> "网页链接"
            }
            return CommentLink(CommentLinkType.WEB, label, raw, raw)
        }
        return null
    }
}
