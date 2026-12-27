package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import com.bililitetv.util.CodecHelper
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.BangumiEpisode
import com.bililitetv.model.LiveDanmuInfo
import com.bililitetv.model.VideoshotMeta
import com.bililitetv.model.CommentImage
import com.bililitetv.model.ArticleBlock
import com.bililitetv.model.ArticleDetail
import com.bililitetv.model.BiliRiskControlException
import com.bililitetv.model.CookieHealthStatus
import com.bililitetv.model.UpLiveStatus
import com.bililitetv.model.VideoInteractState
import com.bililitetv.model.CommentItem
import com.bililitetv.model.CommentPageResult
import com.bililitetv.model.DanmakuItem
import com.bililitetv.model.DynamicFeedResult
import com.bililitetv.model.FavFolder
import com.bililitetv.model.HistoryFeedResult
import com.bililitetv.model.PlayStreamInfo
import com.bililitetv.model.QrCodeData
import com.bililitetv.model.QrPollResult
import com.bililitetv.model.QrPollState
import com.bililitetv.model.SavedAccount
import com.bililitetv.model.VideoDetail
import com.bililitetv.model.VideoItem
import com.bililitetv.model.VideoPage
import com.bililitetv.model.LiveStreamInfo
import com.bililitetv.model.PlayerMeta
import com.bililitetv.model.VideoChapter
import com.bililitetv.model.SubtitleTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater


/**
 * Shared HTTP/WBI/risk-control/JSON parsing core for all Bilibili domain APIs.
 */
class BiliApiCore(
    internal val authStorage: AuthStorage,
    internal val httpClient: BiliHttpClient,
    internal val wbiSigner: WbiSigner
) {
    @Volatile
    var onRiskControlAlert: ((code: Int, message: String) -> Unit)? = null

    @Volatile
    private var lastRiskAlertMs = 0L

    internal fun inspectRiskCode(root: JSONObject) {
        val code = root.optInt("code", 0)
        if (code == -412 || code == -352) {
            val msg = if (code == -412) {
                "触发 B 站请求拦截 (-412)，请稍后重试或切换网络"
            } else {
                "触发 B 站风控校验 (-352)，请重新扫码登录或稍后再试"
            }
            val now = System.currentTimeMillis()
            if (now - lastRiskAlertMs > 12_000L) {
                lastRiskAlertMs = now
                onRiskControlAlert?.invoke(code, msg)
            }
            throw BiliRiskControlException(code, msg)
        }
    }

    internal fun parseBiliJson(raw: String?): JSONObject {
        val root = JSONObject(raw.orEmpty())
        inspectRiskCode(root)
        return root
    }

    internal fun parseCommentObj(
        obj: JSONObject,
        isTop: Boolean,
        parsePreviews: Boolean = true
    ): CommentItem {
        val contentObj = obj.optJSONObject("content")
        val picsArr = contentObj?.optJSONArray("pictures")
        val pics = mutableListOf<CommentImage>()
        if (picsArr != null) {
            for (i in 0 until picsArr.length()) {
                val p = picsArr.optJSONObject(i) ?: continue
                val src = normalizeUrl(p.optString("img_src"))
                if (src.isNotBlank()) {
                    pics.add(CommentImage(src, p.optInt("img_width"), p.optInt("img_height")))
                }
            }
        }
        val previews = mutableListOf<CommentItem>()
        if (parsePreviews) {
            val subArr = obj.optJSONArray("replies")
            if (subArr != null) {
                val limit = minOf(subArr.length(), 2)
                for (i in 0 until limit) {
                    subArr.optJSONObject(i)?.let { sub ->
                        previews.add(parseCommentObj(sub, isTop = false, parsePreviews = false))
                    }
                }
            }
        }
        val mem = obj.optJSONObject("member")
        val rawFace = mem?.optString("avatar").orEmpty()
        val faceUrl = if (rawFace.startsWith("http://")) "https://" + rawFace.removePrefix("http://") else rawFace
        val vipObj = mem?.optJSONObject("vip")
        val isVip = (vipObj?.optInt("vipStatus", 0) ?: 0) == 1
        val vipLabel = if (isVip) {
            vipObj?.optJSONObject("label")?.optString("text").orEmpty().ifBlank { "大会员" }
        } else ""
        val ipLoc = normalizeIpLocation(obj.optJSONObject("reply_control")?.optString("location").orEmpty())
        val emoteMap = mutableMapOf<String, String>()
        val emoteObj = contentObj?.optJSONObject("emote")
        if (emoteObj != null) {
            val keys = emoteObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val eUrl = normalizeUrl(emoteObj.optJSONObject(key)?.optString("url").orEmpty())
                if (key.isNotBlank() && eUrl.isNotBlank()) {
                    emoteMap[key] = eUrl
                }
            }
        }
        val msg = contentObj?.optString("message").orEmpty()
        return CommentItem(
            rpid = obj.optLong("rpid", 0L),
            author = mem?.optString("uname").orEmpty(),
            content = msg,
            likes = obj.optInt("like", 0),
            replyCount = obj.optInt("rcount", 0),
            isTop = isTop,
            upLiked = obj.optJSONObject("up_action")?.optBoolean("like", false) == true,
            ctimeSec = obj.optLong("ctime", 0L),
            images = pics,
            previewReplies = previews,
            mid = mem?.optString("mid")?.toLongOrNull() ?: obj.optLong("mid", 0L),
            avatar = faceUrl,
            level = mem?.optJSONObject("level_info")?.optInt("current_level", 0) ?: 0,
            links = com.bililitetv.util.CommentLinkParser.parse(msg, contentObj?.optJSONObject("jump_url")),
            isVip = isVip,
            vipLabel = vipLabel,
            ipLocation = ipLoc,
            emotes = emoteMap
        )
    }

    internal fun parseUgcSeasonEpisodes(ugcSeason: JSONObject?): List<BangumiEpisode> {
        if (ugcSeason == null) return emptyList()
        val sections = ugcSeason.optJSONArray("sections") ?: return emptyList()
        val out = mutableListOf<BangumiEpisode>()
        for (i in 0 until sections.length()) {
            val eps = sections.optJSONObject(i)?.optJSONArray("episodes") ?: continue
            for (j in 0 until eps.length()) {
                val ep = eps.optJSONObject(j) ?: continue
                val bvid = ep.optString("bvid")
                val cid = ep.optLong("cid")
                if (bvid.isBlank() || cid <= 0L) continue
                val epCover = ep.optJSONObject("arc")?.optString("pic").orEmpty()
                    .ifBlank { ep.optString("cover") }
                    .ifBlank { ugcSeason.optString("cover") }
                out.add(
                    BangumiEpisode(
                        epId = 0L,
                        aid = ep.optLong("aid"),
                        bvid = bvid,
                        cid = cid,
                        title = ep.optString("title").ifBlank { "第 ${out.size + 1} 集" },
                        coverUrl = normalizeUrl(epCover)
                    )
                )
            }
        }
        return out
    }

    internal fun parseCountText(raw: String): Long {
        val s = raw.trim()
        if (s.isBlank()) return 0L
        return when {
            s.endsWith("万") -> ((s.removeSuffix("万").toDoubleOrNull() ?: 0.0) * 10000).toLong()
            s.endsWith("亿") -> ((s.removeSuffix("亿").toDoubleOrNull() ?: 0.0) * 100000000).toLong()
            else -> s.toLongOrNull() ?: 0L
        }
    }

    internal fun extractBalancedJsonObject(html: String, marker: String): String? =
        com.bililitetv.util.BiliHtmlParser.extractBalancedJsonObject(html, marker)

    internal fun unescapeHtml(raw: String): String =
        com.bililitetv.util.BiliHtmlParser.unescapeHtml(raw)

    internal fun normalizeIpLocation(raw: String): String = Companion.normalizeIpLocation(raw)

    companion object {
        fun normalizeIpLocation(raw: String): String {
            val cleaned = raw.trim()
            if (cleaned.isBlank()) return ""
            return cleaned
                .replace(Regex("""^(?:IP\s*)?属地\s*[:：]?\s*""", RegexOption.IGNORE_CASE), "")
                .trim()
        }
    }

    internal fun normalizeUrl(raw: String): String = when {
        raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
        raw.startsWith("//") -> "https:$raw"
        else -> raw
    }

    internal fun parseDurationText(text: String): Int {
        val parts = text.split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            else -> 0
        }
    }

    internal fun parseChineseCount(text: String): Long {
        if (text.endsWith("万")) {
            return ((text.removeSuffix("万").toDoubleOrNull() ?: 0.0) * 10_000).toLong()
        }
        if (text.endsWith("亿")) {
            return ((text.removeSuffix("亿").toDoubleOrNull() ?: 0.0) * 100_000_000).toLong()
        }
        return text.toLongOrNull() ?: 0L
    }
}
