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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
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
 * Comments, sub-replies, UP space, follows, opus dynamics, and long-form article APIs.
 */
class BiliSocialApi(private val core: BiliApiCore) {

    private val upAvatarCache = object : LinkedHashMap<Long, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, String>?): Boolean = size > 400
    }

    private fun resolveUpAvatar(mid: Long): String {
        if (mid <= 0L) return ""
        synchronized(upAvatarCache) { upAvatarCache[mid] }?.let { return it }
        val face = runCatching {
            core.httpClient.get("https://api.bilibili.com/x/web-interface/card?mid=$mid").use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val f = root.optJSONObject("data")?.optJSONObject("card")?.optString("face").orEmpty()
                core.normalizeUrl(f)
            }
        }.getOrDefault("")
        if (face.isNotBlank()) {
            synchronized(upAvatarCache) { upAvatarCache[mid] = face }
        }
        return face
    }

    suspend fun fetchHotComments(aid: Long): List<CommentItem> = withContext(Dispatchers.IO) {
        runCatching {
            val params = mapOf(
                "oid" to aid.toString(),
                "type" to "1",
                "mode" to "3"
            )
            val url = try {
                "https://api.bilibili.com/x/v2/reply/wbi/main?${core.wbiSigner.signParams(params)}"
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                "https://api.bilibili.com/x/v2/reply/main?oid=$aid&type=1&mode=3"
            }
            core.httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")
                    ?.optJSONArray("replies") ?: return@use emptyList()
                val out = mutableListOf<CommentItem>()
                for (i in 0 until arr.length().coerceAtMost(20)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(core.parseCommentObj(obj, isTop = false))
                }
                out
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun fetchCommentsPage(aid: Long, nextCursor: Int = 0, sortMode: Int = 3): CommentPageResult =
        withContext(Dispatchers.IO) {
            val wbiResult = runCatching {
                val params = linkedMapOf(
                    "oid" to aid.toString(),
                    "type" to "1",
                    "mode" to sortMode.toString(),
                    "plat" to "1",
                    "web_location" to "1315875",
                    "next" to nextCursor.toString()
                )
                if (nextCursor == 0) {
                    params["pagination_str"] = """{"offset":""}"""
                }
                val url = try {
                    "https://api.bilibili.com/x/v2/reply/wbi/main?${core.wbiSigner.signParams(params)}"
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    "https://api.bilibili.com/x/v2/reply/main?oid=$aid&type=1&mode=$sortMode&next=$nextCursor"
                }
                core.httpClient.get(url).use { resp ->
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val code = root.optInt("code", -1)
                    if (code != 0) {
                        throw IllegalStateException("wbi reply code=$code msg=${root.optString("message")}")
                    }
                    val data = root.optJSONObject("data")
                        ?: return@use CommentPageResult(emptyList(), nextCursor, true)
                    val cursor = data.optJSONObject("cursor")
                    val out = mutableListOf<CommentItem>()
                    if (nextCursor == 0) {
                        val topArr = data.optJSONArray("top_replies")
                        if (topArr != null) {
                            for (i in 0 until topArr.length()) {
                                topArr.optJSONObject(i)?.let { out.add(core.parseCommentObj(it, isTop = true)) }
                            }
                        }
                        data.optJSONObject("top")?.optJSONObject("upper")?.let { upper ->
                            if (out.none { it.rpid == upper.optLong("rpid", -1L) }) {
                                out.add(0, core.parseCommentObj(upper, isTop = true))
                            }
                        }
                    }
                    val arr = data.optJSONArray("replies")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val parsed = core.parseCommentObj(obj, isTop = false)
                            if (out.none { it.rpid == parsed.rpid }) out.add(parsed)
                        }
                    }
                    CommentPageResult(
                        items = out,
                        nextCursor = cursor?.optInt("next", nextCursor + 1) ?: (nextCursor + 1),
                        isEnd = cursor?.optBoolean("is_end", out.isEmpty()) ?: out.isEmpty()
                    )
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()

            if (wbiResult != null && (wbiResult.items.isNotEmpty() || nextCursor > 0)) {
                return@withContext wbiResult
            }

            ensureActive()
            // Fallback to classic /x/v2/reply endpoint when WBI reply API returns code!=0 or empty page 0
            runCatching {
                val pn = nextCursor + 1
                val sort = if (sortMode == 3) 2 else 0
                val fallbackUrl = "https://api.bilibili.com/x/v2/reply?type=1&oid=$aid&pn=$pn&ps=20&sort=$sort"
                core.httpClient.get(fallbackUrl).use { resp ->
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val code = root.optInt("code", -1)
                    if (code != 0) {
                        com.bililitetv.util.CrashLogger.logError("COMMENT", "Fallback reply failed aid=$aid code=$code msg=${root.optString("message")}")
                        return@use CommentPageResult(emptyList(), nextCursor, true)
                    }
                    val data = root.optJSONObject("data")
                        ?: return@use CommentPageResult(emptyList(), nextCursor, true)
                    val out = mutableListOf<CommentItem>()
                    if (pn == 1) {
                        data.optJSONArray("top_replies")?.let { topArr ->
                            for (i in 0 until topArr.length()) {
                                topArr.optJSONObject(i)?.let { out.add(core.parseCommentObj(it, isTop = true)) }
                            }
                        }
                        data.optJSONArray("hots")?.let { hots ->
                            for (i in 0 until hots.length()) {
                                val parsed = hots.optJSONObject(i)?.let { core.parseCommentObj(it, isTop = false) } ?: continue
                                if (out.none { it.rpid == parsed.rpid }) out.add(parsed)
                            }
                        }
                    }
                    val arr = data.optJSONArray("replies")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val parsed = core.parseCommentObj(obj, isTop = false)
                            if (out.none { it.rpid == parsed.rpid }) out.add(parsed)
                        }
                    }
                    val pageObj = data.optJSONObject("page")
                    val totalCount = pageObj?.optInt("count", 0) ?: 0
                    val isEnd = out.isEmpty() || (totalCount > 0 && pn * 20 >= totalCount)
                    CommentPageResult(items = out, nextCursor = pn, isEnd = isEnd)
                }
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                com.bililitetv.util.CrashLogger.logError("COMMENT", "fetchCommentsPage failed aid=$aid", err)
                wbiResult ?: CommentPageResult(emptyList(), nextCursor, true)
            }
        }

    suspend fun fetchSubReplies(aid: Long, rootRpid: Long, page: Int = 1): List<CommentItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://api.bilibili.com/x/v2/reply/reply?type=1&oid=$aid&root=$rootRpid&pn=$page&ps=15"
                core.httpClient.get(url).use { resp ->
                    val arr = JSONObject(resp.body?.string().orEmpty())
                        .optJSONObject("data")
                        ?.optJSONArray("replies") ?: return@use emptyList()
                    val out = mutableListOf<CommentItem>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        out.add(core.parseCommentObj(obj, isTop = false, parsePreviews = false))
                    }
                    out
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
        }

    suspend fun likeComment(aid: Long, rpid: Long): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/v2/reply/action",
                mapOf(
                    "type" to "1",
                    "oid" to aid.toString(),
                    "rpid" to rpid.toString(),
                    "action" to "1",
                    "csrf" to core.authStorage.biliJct
                )
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun checkFollowing(mid: Long): Boolean = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn() || mid <= 0L) return@withContext false
        runCatching {
            core.httpClient.get("https://api.bilibili.com/x/relation?fid=$mid").use { resp ->
                val attr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")?.optInt("attribute", 0) ?: 0
                attr == 2 || attr == 6
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun modifyFollow(mid: Long, follow: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank() || mid <= 0L) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/relation/modify",
                mapOf(
                    "fid" to mid.toString(),
                    "act" to if (follow) "1" else "2",
                    "re_src" to "11",
                    "csrf" to core.authStorage.biliJct
                )
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun fetchUpSpaceVideos(mid: Long, page: Int = 1, order: String = "pubdate"): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val params = mapOf(
                "mid" to mid.toString(),
                "pn" to page.toString(),
                "ps" to "20",
                "order" to order
            )
            val url = "https://api.bilibili.com/x/space/wbi/arc/search?${core.wbiSigner.signParams(params)}"
            core.httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw IllegalStateException(root.optString("message").ifBlank { "获取 UP 主投稿失败" })
                }
                val arr = root
                    .optJSONObject("data")
                    ?.optJSONObject("list")
                    ?.optJSONArray("vlist") ?: return@withContext emptyList()
                val upFace = resolveUpAvatar(mid)
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("aid", 0L),
                            cid = 0L,
                            title = obj.optString("title"),
                            coverUrl = core.normalizeUrl(obj.optString("pic")),
                            author = obj.optString("author"),
                            upMid = mid,
                            avatarUrl = upFace,
                            durationSec = core.parseDurationText(obj.optString("length")),
                            viewCount = obj.optLong("play", 0L),
                            pubDateSec = obj.optLong("created", 0L)
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchUpSpaceArticles(mid: Long, page: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        if (mid <= 0L) return@withContext emptyList()
        val query = core.wbiSigner.signParams(
            mapOf(
                "mid" to mid.toString(),
                "pn" to page.toString(),
                "ps" to "20",
                "sort" to "publish_time"
            )
        )
        val url = "https://api.bilibili.com/x/space/wbi/article?$query"
        core.httpClient.get(url).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("专栏列表请求失败 HTTP ${resp.code}")
            val root = JSONObject(resp.body?.string().orEmpty())
            core.inspectRiskCode(root)
            val arr = root.optJSONObject("data")?.optJSONArray("articles") ?: return@use emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cvId = o.optLong("id")
                if (cvId <= 0L) continue
                val imgs = o.optJSONArray("image_urls")
                val cover = if (imgs != null && imgs.length() > 0) core.normalizeUrl(imgs.optString(0)) else core.normalizeUrl(o.optString("banner_url"))
                val stats = o.optJSONObject("stats")
                val authorObj = o.optJSONObject("author")
                out.add(
                    VideoItem(
                        bvid = "cv$cvId",
                        aid = cvId,
                        cid = 0L,
                        title = core.unescapeHtml(o.optString("title")),
                        coverUrl = cover,
                        author = authorObj?.optString("name").orEmpty().ifBlank { "专栏" },
                        durationSec = 0,
                        viewCount = stats?.optLong("view") ?: 0L,
                        upMid = mid,
                        recommendReason = "专栏"
                    )
                )
            }
            out
        }
    }

    suspend fun fetchUpSpaceDynamics(mid: Long, offset: String = ""): DynamicFeedResult = withContext(Dispatchers.IO) {
        if (mid <= 0L) return@withContext DynamicFeedResult(emptyList(), "")
        val sb = StringBuilder("https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/space?host_mid=$mid&features=itemOpusStyle")
        if (offset.isNotBlank()) sb.append("&offset=").append(URLEncoder.encode(offset, "UTF-8"))
        core.httpClient.get(sb.toString()).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("空间动态请求失败 HTTP ${resp.code}")
            val root = JSONObject(resp.body?.string().orEmpty())
            core.inspectRiskCode(root)
            val data = root.optJSONObject("data") ?: return@use DynamicFeedResult(emptyList(), "")
            val nextOffset = if (data.optBoolean("has_more", false)) data.optString("offset") else ""
            val arr = data.optJSONArray("items") ?: return@withContext DynamicFeedResult(emptyList(), nextOffset)
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val dynId = item.optString("id_str").trim()
                val modules = item.optJSONObject("modules") ?: continue
                val author = modules.optJSONObject("module_author")?.optString("name").orEmpty()
                val pubTime = modules.optJSONObject("module_author")?.optString("pub_time").orEmpty()
                val dyn = modules.optJSONObject("module_dynamic")
                val major = dyn?.optJSONObject("major")
                val archive = major?.optJSONObject("archive")
                if (archive != null && archive.optString("bvid").isNotBlank()) {
                    out.add(
                        VideoItem(
                            bvid = archive.optString("bvid"),
                            aid = archive.optString("aid").toLongOrNull() ?: 0L,
                            cid = 0L,
                            title = core.unescapeHtml(archive.optString("title")),
                            coverUrl = core.normalizeUrl(archive.optString("cover")),
                            author = author,
                            durationSec = core.parseDurationText(archive.optString("duration_text")),
                            viewCount = core.parseCountText(archive.optJSONObject("stat")?.optString("play").orEmpty()),
                            upMid = mid,
                            recommendReason = pubTime.ifBlank { "视频动态" }
                        )
                    )
                } else if (dynId.isNotBlank()) {
                    val opus = major?.optJSONObject("opus")
                    val opusTitle = opus?.optString("title").orEmpty()
                    val summary = opus?.optJSONObject("summary")?.optString("text").orEmpty()
                    val desc = dyn?.optJSONObject("desc")?.optString("text").orEmpty()
                    val displayTitle = listOf(opusTitle, summary, desc).firstOrNull { it.isNotBlank() }
                        ?.replace("\n", " ")?.trim()?.take(48) ?: "动态更新"
                    val opusPics = opus?.optJSONArray("pics")
                    val drawItems = major?.optJSONObject("draw")?.optJSONArray("items")
                    val cover = when {
                        opusPics != null && opusPics.length() > 0 -> core.normalizeUrl(opusPics.optJSONObject(0)?.optString("url").orEmpty())
                        drawItems != null && drawItems.length() > 0 -> core.normalizeUrl(drawItems.optJSONObject(0)?.optString("src").orEmpty())
                        else -> core.normalizeUrl(modules.optJSONObject("module_author")?.optString("face").orEmpty())
                    }
                    out.add(
                        VideoItem(
                            bvid = "opus_$dynId",
                            aid = 0L,
                            cid = 0L,
                            title = displayTitle,
                            coverUrl = cover,
                            author = author.ifBlank { "动态" },
                            durationSec = 0,
                            viewCount = 0L,
                            upMid = mid,
                            recommendReason = if (pubTime.isNotBlank()) "动态 · $pubTime" else "图文动态"
                        )
                    )
                }
            }
            DynamicFeedResult(out, nextOffset)
        }
    }

    suspend fun fetchDynamicDetail(opusId: String): ArticleDetail? = withContext(Dispatchers.IO) {
        val cleanId = opusId.trim()
        if (cleanId.isBlank()) return@withContext null
        runCatching {
            val url = "https://api.bilibili.com/x/polymer/web-dynamic/v1/detail?id=$cleanId&features=itemOpusStyle"
            core.httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                core.inspectRiskCode(root)
                val item = root.optJSONObject("data")?.optJSONObject("item") ?: return@use null
                val modules = item.optJSONObject("modules") ?: return@use null
                val authorObj = modules.optJSONObject("module_author")
                val authorName = authorObj?.optString("name").orEmpty().ifBlank { "B 站用户" }
                val authorMid = authorObj?.optLong("mid", 0L) ?: 0L
                val pubTime = authorObj?.optString("pub_time").orEmpty()

                val dyn = modules.optJSONObject("module_dynamic")
                val major = dyn?.optJSONObject("major")
                val opus = major?.optJSONObject("opus")
                val blocks = mutableListOf<ArticleBlock>()

                val title = opus?.optString("title").orEmpty().ifBlank { "$authorName 的动态" }
                appendDynamicBodyBlocks(dyn, blocks, isQuote = false)

                val orig = item.optJSONObject("orig")
                if (orig != null) {
                    val origModules = orig.optJSONObject("modules")
                    val origAuthor = origModules?.optJSONObject("module_author")?.optString("name").orEmpty().ifBlank { "原作者" }
                    blocks.add(ArticleBlock(isImage = false, text = "转发自 @$origAuthor", isHeading = true))
                    appendDynamicBodyBlocks(origModules?.optJSONObject("module_dynamic"), blocks, isQuote = true)
                }

                ArticleDetail(
                    title = title,
                    author = authorName,
                    authorMid = authorMid,
                    publishTime = pubTime,
                    sourceUrl = "https://www.bilibili.com/opus/$cleanId",
                    blocks = blocks
                )
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    private fun appendDynamicBodyBlocks(dyn: JSONObject?, blocks: MutableList<ArticleBlock>, isQuote: Boolean) {
        if (dyn == null) return
        val major = dyn.optJSONObject("major")
        val opus = major?.optJSONObject("opus")
        val summaryText = opus?.optJSONObject("summary")?.optString("text").orEmpty()
        val descText = dyn.optJSONObject("desc")?.optString("text").orEmpty()
        val bodyText = if (summaryText.isNotBlank()) summaryText else descText

        bodyText.split("\n").map { it.trim() }.filter { it.isNotBlank() }.forEach { para ->
            blocks.add(ArticleBlock(isImage = false, text = para, isQuote = isQuote))
        }

        val opusPics = opus?.optJSONArray("pics")
        if (opusPics != null) {
            for (i in 0 until opusPics.length()) {
                val picUrl = core.normalizeUrl(opusPics.optJSONObject(i)?.optString("url").orEmpty())
                if (picUrl.isNotBlank()) blocks.add(ArticleBlock(isImage = true, imageUrl = picUrl))
            }
        }
        val drawItems = major?.optJSONObject("draw")?.optJSONArray("items")
        if (drawItems != null) {
            for (i in 0 until drawItems.length()) {
                val picUrl = core.normalizeUrl(drawItems.optJSONObject(i)?.optString("src").orEmpty())
                if (picUrl.isNotBlank()) blocks.add(ArticleBlock(isImage = true, imageUrl = picUrl))
            }
        }
        val archive = major?.optJSONObject("archive")
        if (archive != null && archive.optString("title").isNotBlank()) {
            blocks.add(ArticleBlock(isImage = false, text = "关联视频：${core.unescapeHtml(archive.optString("title"))}", isQuote = true))
            val cover = core.normalizeUrl(archive.optString("cover"))
            if (cover.isNotBlank()) blocks.add(ArticleBlock(isImage = true, imageUrl = cover))
        }
    }

    suspend fun fetchArticleDetail(cvId: String): ArticleDetail? = withContext(Dispatchers.IO) {
        val cleanId = cvId.trim().removePrefix("cv").removePrefix("CV")
        if (cleanId.isBlank()) return@withContext null
        runCatching {
            var title = "专栏 · cv$cleanId"
            var author = "B 站作者"
            var authorMid = 0L
            runCatching {
                core.httpClient.get("https://api.bilibili.com/x/article/viewinfo?id=$cleanId").use { infoResp ->
                    val data = JSONObject(infoResp.body?.string().orEmpty()).optJSONObject("data")
                    if (data != null) {
                        val t = data.optString("title").trim()
                        if (t.isNotBlank()) title = t
                        val a = data.optString("author_name").trim()
                        if (a.isNotBlank()) author = a
                        authorMid = data.optLong("mid", 0L)
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }

            ensureActive()
            val blocks = mutableListOf<ArticleBlock>()
            // 0) Try official Web Opus JSON API first (resilient to HTML layout changes)
            runCatching {
                val opusRespUrl = "https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/detail?id=cv$cleanId"
                core.httpClient.get(opusRespUrl).use { oResp ->
                    if (oResp.isSuccessful) {
                        val oRoot = core.parseBiliJson(oResp.body?.string())
                        val oModules = oRoot.optJSONObject("data")?.optJSONObject("item")?.optJSONArray("modules")
                        if (oModules != null) {
                            for (i in 0 until oModules.length()) {
                                val mod = oModules.optJSONObject(i) ?: continue
                                val paras = mod.optJSONObject("module_content")?.optJSONArray("paragraphs") ?: continue
                                for (pIdx in 0 until paras.length()) {
                                    val p = paras.optJSONObject(pIdx) ?: continue
                                    val pType = p.optInt("para_type", 1)
                                    if (pType == 2) {
                                        val pics = p.optJSONObject("pic")?.optJSONArray("pics")
                                        if (pics != null) {
                                            for (k in 0 until pics.length()) {
                                                val u = core.normalizeUrl(pics.optJSONObject(k)?.optString("url").orEmpty())
                                                if (u.startsWith("https://")) blocks.add(ArticleBlock(isImage = true, imageUrl = u))
                                            }
                                        }
                                    } else {
                                        val nodes = p.optJSONObject("text")?.optJSONArray("nodes") ?: continue
                                        val sb = StringBuilder()
                                        for (nIdx in 0 until nodes.length()) {
                                            val words = nodes.optJSONObject(nIdx)?.optJSONObject("word")?.optString("words").orEmpty()
                                            if (words.isNotBlank()) sb.append(words)
                                        }
                                        val clean = sb.toString().trim()
                                        if (clean.isNotBlank()) {
                                            val firstBold = nodes.optJSONObject(0)?.optJSONObject("word")?.optJSONObject("style")?.optBoolean("bold") == true
                                            blocks.add(
                                                ArticleBlock(
                                                    isImage = false,
                                                    text = clean,
                                                    isHeading = (pType == 1 && clean.length <= 28 && firstBold),
                                                    isQuote = (pType == 4)
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }.onFailure { if (it is CancellationException) throw it }

            ensureActive()
            if (blocks.isEmpty()) core.httpClient.get("https://www.bilibili.com/read/cv$cleanId").use { htmlResp ->
                val html = htmlResp.body?.string().orEmpty()
                // 1) Try modern Opus __INITIAL_STATE__ JSON using string-aware balanced brace scanner
                val stateJson = core.extractBalancedJsonObject(html, "window.__INITIAL_STATE__")
                if (stateJson != null) {
                    runCatching {
                        val stateObj = JSONObject(stateJson)
                        val detailModules = stateObj.optJSONObject("detail")?.optJSONArray("modules")
                        if (detailModules != null) {
                            for (i in 0 until detailModules.length()) {
                                val mod = detailModules.optJSONObject(i) ?: continue
                                val paras = mod.optJSONObject("module_content")?.optJSONArray("paragraphs") ?: continue
                                for (pIdx in 0 until paras.length()) {
                                    val p = paras.optJSONObject(pIdx) ?: continue
                                    val pType = p.optInt("para_type", 1)
                                    if (pType == 2) {
                                        val pics = p.optJSONObject("pic")?.optJSONArray("pics")
                                        if (pics != null) {
                                            for (k in 0 until pics.length()) {
                                                val u = core.normalizeUrl(pics.optJSONObject(k)?.optString("url").orEmpty())
                                                if (u.startsWith("https://")) blocks.add(ArticleBlock(isImage = true, imageUrl = u))
                                            }
                                        }
                                    } else {
                                        val nodes = p.optJSONObject("text")?.optJSONArray("nodes") ?: continue
                                        val sb = StringBuilder()
                                        for (nIdx in 0 until nodes.length()) {
                                            val node = nodes.optJSONObject(nIdx) ?: continue
                                            val words = node.optJSONObject("word")?.optString("words").orEmpty()
                                            if (words.isNotBlank()) sb.append(words)
                                        }
                                        val clean = sb.toString().trim()
                                        if (clean.isNotBlank()) {
                                            val firstBold = nodes.optJSONObject(0)?.optJSONObject("word")?.optJSONObject("style")?.optBoolean("bold") == true
                                            blocks.add(
                                                ArticleBlock(
                                                    isImage = false,
                                                    text = clean,
                                                    isHeading = (pType == 1 && clean.length <= 28 && firstBold),
                                                    isQuote = (pType == 4)
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 2) Fallback to classic article-holder HTML parsing
                if (blocks.isEmpty()) {
                    val contentStart = html.indexOf("article-holder").let { if (it >= 0) it else 0 }
                    val slice = html.substring(contentStart)
                    val tokenRegex = Regex("""(?is)<img[^>]+(?:data-src|src)=["']([^"']+)["'][^>]*>|<h[1-6][^>]*>(.*?)</h[1-6]>|<blockquote[^>]*>(.*?)</blockquote>|<p[^>]*>(.*?)</p>""")
                    val stripTag = Regex("""<[^>]+>""")
                    var totalFound = 0
                    tokenRegex.findAll(slice).forEach { m ->
                        totalFound += 1
                        if (blocks.size >= 400) return@forEach
                        val imgSrc = m.groupValues[1]
                        val hBody = m.groupValues[2]
                        val qBody = m.groupValues[3]
                        val pBody = m.groupValues[4]
                        when {
                            imgSrc.isNotBlank() -> {
                                val norm = core.normalizeUrl(imgSrc)
                                if (norm.startsWith("https://") && !norm.contains("face") && !norm.contains("emoji")) {
                                    blocks.add(ArticleBlock(isImage = true, imageUrl = norm))
                                }
                            }
                            hBody.isNotBlank() -> {
                                val clean = core.unescapeHtml(stripTag.replace(hBody, "")).trim()
                                if (clean.isNotBlank()) blocks.add(ArticleBlock(isImage = false, text = clean, isHeading = true))
                            }
                            qBody.isNotBlank() -> {
                                val clean = core.unescapeHtml(stripTag.replace(qBody, "")).trim()
                                if (clean.isNotBlank()) blocks.add(ArticleBlock(isImage = false, text = clean, isQuote = true))
                            }
                            pBody.isNotBlank() -> {
                                val clean = core.unescapeHtml(stripTag.replace(pBody, "")).trim()
                                if (clean.isNotBlank()) blocks.add(ArticleBlock(isImage = false, text = clean))
                            }
                        }
                    }
                    if (totalFound > 400) {
                        blocks.add(ArticleBlock(isImage = false, text = "（正文过长，后续内容可点击右上角「手机扫码」继续查看）", isQuote = true))
                    }
                }
            }

            ArticleDetail(
                title = title,
                author = author,
                authorMid = authorMid,
                publishTime = "cv$cleanId",
                sourceUrl = "https://www.bilibili.com/read/cv$cleanId",
                blocks = blocks
            )
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }
}
