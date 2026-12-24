package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import com.bililitetv.util.CodecHelper
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.BangumiEpisode
import com.bililitetv.model.LiveDanmuInfo
import com.bililitetv.model.VideoshotMeta
import com.bililitetv.model.CommentImage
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

class BiliApi(
    private val authStorage: AuthStorage,
    private val httpClient: BiliHttpClient,
    private val wbiSigner: WbiSigner
) {

    suspend fun ensureBuvid() = withContext(Dispatchers.IO) {
        if (authStorage.buvid4.isNotBlank()) return@withContext
        runCatching {
            httpClient.get("https://api.bilibili.com/x/frontend/finger/spi").use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val b3 = data.optString("b_3")
                val b4 = data.optString("b_4")
                if (b3.isNotBlank()) authStorage.buvid3 = b3
                if (b4.isNotBlank()) authStorage.buvid4 = b4
            }
        }
    }

    /**
     * Web homepage recommendation feed (same recommendation source as newBV).
     */
    suspend fun fetchWebRecommendations(
        freshIdx: Int = 1,
        freshIdx1h: Int = freshIdx,
        pageSize: Int = 16
    ): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val baseParams = mapOf(
                "fresh_type" to "4",
                "feed_version" to "V8",
                "brush" to freshIdx.toString(),
                "fresh_idx" to freshIdx.toString(),
                "fresh_idx_1h" to freshIdx1h.toString(),
                "ps" to pageSize.toString(),
                "y_num" to "4"
            )
            val url = try {
                "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd?${wbiSigner.signParams(baseParams)}"
            } catch (_: Exception) {
                val q = baseParams.entries.joinToString("&") { "${it.key}=${it.value}" }
                "https://api.bilibili.com/x/web-interface/index/top/feed/rcmd?$q"
            }

            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw IllegalStateException("推荐接口错误: ${root.optString("message")}")
                }
                val items = root.optJSONObject("data")?.optJSONArray("item") ?: return@withContext emptyList()
                val result = mutableListOf<VideoItem>()
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    val gotoType = obj.optString("goto", "av")
                    if (bvid.isBlank() || (gotoType.isNotBlank() && gotoType != "av")) continue
                    result.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("id", 0L),
                            cid = obj.optLong("cid", 0L),
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("pic")),
                            author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                            upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty()),
                            recommendReason = obj.optJSONObject("rcmd_reason")?.optString("content").orEmpty()
                        )
                    )
                }
                result
            }
        }

    suspend fun fetchPopular(page: Int, pageSize: Int = 20): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/web-interface/popular?pn=$page&ps=$pageSize"
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("aid", 0L),
                            cid = obj.optLong("cid", 0L),
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("pic")),
                            author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                            upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchDynamicPortalUps(): List<Pair<Long, String>> = withContext(Dispatchers.IO) {
        if (!authStorage.isLoggedIn()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/polymer/web-dynamic/v1/portal"
        runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")
                    ?.optJSONArray("up_list") ?: return@use emptyList()
                val out = mutableListOf<Pair<Long, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val mid = o.optLong("mid")
                    val name = o.optString("uname").trim()
                    if (mid > 0L && name.isNotBlank()) out.add(mid to name)
                }
                out.take(18)
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchDynamicVideos(offset: String = "", hostMid: Long = 0L): DynamicFeedResult =
        withContext(Dispatchers.IO) {
            val offsetParam = if (offset.isNotBlank()) "&offset=$offset" else ""
            val hostParam = if (hostMid > 0L) "&host_mid=$hostMid" else ""
            val url = "https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/all?type=video$hostParam$offsetParam"
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw AuthExpiredException("登录已失效或未登录，请扫码查看关注动态")
                }
                val data = root.optJSONObject("data") ?: return@withContext DynamicFeedResult(emptyList(), "")
                val nextOffset = data.optString("offset")
                val arr = data.optJSONArray("items") ?: return@withContext DynamicFeedResult(emptyList(), nextOffset)
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val modules = item.optJSONObject("modules") ?: continue
                    val authorObj = modules.optJSONObject("module_author")
                    val author = authorObj?.optString("name").orEmpty()
                    val archive = modules.optJSONObject("module_dynamic")
                        ?.optJSONObject("major")
                        ?.optJSONObject("archive") ?: continue
                    val bvid = archive.optString("bvid")
                    if (bvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = archive.optString("aid").toLongOrNull() ?: 0L,
                            cid = 0L,
                            title = archive.optString("title"),
                            coverUrl = normalizeUrl(archive.optString("cover")),
                            author = author,
                            durationSec = parseDurationText(archive.optString("duration_text")),
                            viewCount = parseChineseCount(archive.optJSONObject("stat")?.optString("play").orEmpty()),
                            upMid = authorObj?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(authorObj?.optString("face").orEmpty())
                        )
                    )
                }
                DynamicFeedResult(out, nextOffset)
            }
        }

    suspend fun fetchHistory(maxId: Long = 0L, viewAt: Long = 0L): HistoryFeedResult =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/web-interface/history/cursor?max=$maxId&view_at=$viewAt&type=archive&ps=20"
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw AuthExpiredException("登录已失效或未登录，请扫码查看观看历史")
                }
                val data = root.optJSONObject("data") ?: return@withContext HistoryFeedResult(emptyList(), 0L, 0L)
                val cursor = data.optJSONObject("cursor")
                val arr = data.optJSONArray("list") ?: return@withContext HistoryFeedResult(emptyList(), 0L, 0L)
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val history = obj.optJSONObject("history") ?: continue
                    val bvid = history.optString("bvid")
                    if (bvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = history.optLong("oid", 0L),
                            cid = history.optLong("cid", 0L),
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("cover")),
                            author = obj.optString("author_name"),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = 0L,
                            progressSec = obj.optInt("progress", 0).let { if (it < 0) -1 else it },
                            upMid = obj.optLong("author_mid", 0L),
                            avatarUrl = normalizeUrl(obj.optString("author_face"))
                        )
                    )
                }
                HistoryFeedResult(
                    items = out,
                    maxId = cursor?.optLong("max", 0L) ?: 0L,
                    viewAt = cursor?.optLong("view_at", 0L) ?: 0L
                )
            }
        }

    suspend fun fetchToView(): List<VideoItem> = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/x/v2/history/toview"
        httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            if (root.optInt("code", -1) != 0) {
                throw AuthExpiredException("登录已失效或未登录，请扫码查看稍后再看")
            }
            val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val bvid = obj.optString("bvid")
                if (bvid.isBlank()) continue
                out.add(
                    VideoItem(
                        bvid = bvid,
                        aid = obj.optLong("aid", 0L),
                        cid = obj.optLong("cid", 0L),
                        title = obj.optString("title"),
                        coverUrl = normalizeUrl(obj.optString("pic")),
                        author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                        durationSec = obj.optInt("duration", 0),
                        viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                        progressSec = obj.optInt("progress", 0).coerceAtLeast(0),
                        upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                        avatarUrl = normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty())
                    )
                )
            }
            out
        }
    }

    suspend fun fetchFavFolders(): List<FavFolder> = withContext(Dispatchers.IO) {
        val uid = authStorage.dedeUserId
        if (uid.isBlank()) throw AuthExpiredException("请先扫码登录以查看收藏夹")
        val url = "https://api.bilibili.com/x/v3/fav/folder/created/list-all?up_mid=$uid"
        httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
            val out = mutableListOf<FavFolder>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.add(
                    FavFolder(
                        id = obj.optLong("id", 0L),
                        title = obj.optString("title"),
                        mediaCount = obj.optInt("media_count", 0)
                    )
                )
            }
            out
        }
    }

    suspend fun fetchCollectedFavFolders(): List<FavFolder> = withContext(Dispatchers.IO) {
        val uid = authStorage.dedeUserId
        if (uid.isBlank()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/v3/fav/folder/collected/list?pn=1&ps=20&up_mid=$uid&platform=web"
        runCatching {
            httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")?.optJSONArray("list") ?: return@use emptyList()
                val out = mutableListOf<FavFolder>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optLong("id", 0L)
                    if (id <= 0L) continue
                    out.add(
                        FavFolder(
                            id = id,
                            title = obj.optString("title"),
                            mediaCount = obj.optInt("media_count", 0),
                            isCollected = true,
                            isSeason = obj.optInt("type", 11) == 21
                        )
                    )
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun removeVideoFromFavFolder(aid: Long, folderId: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (authStorage.biliJct.isBlank() || aid <= 0L || folderId <= 0L) return@withContext false
            runCatching {
                httpClient.postForm(
                    "https://api.bilibili.com/x/v3/fav/resource/deal",
                    mapOf(
                        "rid" to aid.toString(),
                        "type" to "2",
                        "del_media_ids" to folderId.toString(),
                        "csrf" to authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.getOrDefault(false)
        }

    suspend fun fetchFavSeasonVideos(seasonId: Long, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/space/fav/season/list?season_id=$seasonId&pn=$page&ps=20"
            httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")?.optJSONArray("medias") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    val upper = obj.optJSONObject("upper")
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("id", 0L),
                            cid = 0L,
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("cover")),
                            author = upper?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("cnt_info")?.optLong("play", 0L) ?: 0L,
                            upMid = upper?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(upper?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchFavVideos(mediaId: Long, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/v3/fav/resource/list?media_id=$mediaId&pn=$page&ps=20"
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONArray("medias") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("id", 0L),
                            cid = 0L,
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("cover")),
                            author = obj.optJSONObject("upper")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("cnt_info")?.optLong("play", 0L) ?: 0L,
                            upMid = obj.optJSONObject("upper")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(obj.optJSONObject("upper")?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchHotSearchWords(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = try {
                "https://api.bilibili.com/x/web-interface/wbi/search/square?${wbiSigner.signParams(mapOf("limit" to "10"))}"
            } catch (_: Exception) {
                "https://s.search.bilibili.com/main/hotword"
            }
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONObject("trending")?.optJSONArray("list")
                    ?: root.optJSONArray("list")
                    ?: return@use emptyList()
                val words = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val w = arr.optJSONObject(i)?.optString("keyword").orEmpty()
                    if (w.isNotBlank()) words.add(w)
                }
                words
            }
        }.getOrDefault(emptyList())
    }

    suspend fun searchVideos(keyword: String, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val params = mapOf(
                "search_type" to "video",
                "keyword" to keyword,
                "page" to page.toString()
            )
            val url = try {
                "https://api.bilibili.com/x/web-interface/wbi/search/type?${wbiSigner.signParams(params)}"
            } catch (_: Exception) {
                val enc = URLEncoder.encode(keyword, "UTF-8")
                "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$enc&page=$page"
            }

            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    val cleanTitle = unescapeHtml(obj.optString("title").replace(Regex("<[^>]+>"), ""))
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("aid", 0L),
                            cid = 0L,
                            title = cleanTitle,
                            coverUrl = normalizeUrl(obj.optString("pic")),
                            author = obj.optString("author"),
                            durationSec = parseDurationText(obj.optString("duration")),
                            viewCount = obj.optLong("play", 0L)
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchVideoDetail(bvid: String): VideoDetail = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            if (root.optInt("code", -1) != 0) {
                throw IllegalStateException("获取详情失败: ${root.optString("message")}")
            }
            val data = root.getJSONObject("data")
            val stat = data.optJSONObject("stat")
            val pagesArr = data.optJSONArray("pages")
            val pages = mutableListOf<VideoPage>()
            if (pagesArr != null) {
                for (i in 0 until pagesArr.length()) {
                    val p = pagesArr.optJSONObject(i) ?: continue
                    pages.add(
                        VideoPage(
                            cid = p.optLong("cid", 0L),
                            page = p.optInt("page", i + 1),
                            partTitle = p.optString("part", "P${i + 1}"),
                            durationSec = p.optInt("duration", 0)
                        )
                    )
                }
            }
            val cid = data.optLong("cid", 0L).takeIf { it > 0L }
                ?: pages.firstOrNull()?.cid
                ?: throw IllegalStateException("未找到有效 cid")

            VideoDetail(
                bvid = data.optString("bvid", bvid),
                aid = data.optLong("aid", 0L),
                cid = cid,
                title = data.optString("title"),
                desc = data.optString("desc"),
                coverUrl = normalizeUrl(data.optString("pic")),
                author = data.optJSONObject("owner")?.optString("name").orEmpty(),
                upMid = data.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                viewCount = stat?.optLong("view", 0L) ?: 0L,
                danmakuCount = stat?.optLong("danmaku", 0L) ?: 0L,
                likeCount = stat?.optLong("like", 0L) ?: 0L,
                pages = pages,
                seasonTitle = data.optJSONObject("ugc_season")?.optString("title").orEmpty(),
                seasonEpisodes = parseUgcSeasonEpisodes(data.optJSONObject("ugc_season"))
            )
        }
    }

    suspend fun fetchRelatedVideos(bvid: String): List<VideoItem> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://api.bilibili.com/x/web-interface/archive/related?bvid=$bvid"
            httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return@use emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length().coerceAtMost(12)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rbvid = obj.optString("bvid")
                    if (rbvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = rbvid,
                            aid = obj.optLong("aid", 0L),
                            cid = obj.optLong("cid", 0L),
                            title = obj.optString("title"),
                            coverUrl = normalizeUrl(obj.optString("pic")),
                            author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                            upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchHotComments(aid: Long): List<CommentItem> = withContext(Dispatchers.IO) {
        runCatching {
            val params = mapOf(
                "oid" to aid.toString(),
                "type" to "1",
                "mode" to "3"
            )
            val url = try {
                "https://api.bilibili.com/x/v2/reply/wbi/main?${wbiSigner.signParams(params)}"
            } catch (_: Exception) {
                "https://api.bilibili.com/x/v2/reply/main?oid=$aid&type=1&mode=3"
            }
            httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")
                    ?.optJSONArray("replies") ?: return@use emptyList()
                val out = mutableListOf<CommentItem>()
                for (i in 0 until arr.length().coerceAtMost(20)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    out.add(
                        CommentItem(
                            rpid = obj.optLong("rpid", 0L),
                            author = obj.optJSONObject("member")?.optString("uname").orEmpty(),
                            content = obj.optJSONObject("content")?.optString("message").orEmpty(),
                            likes = obj.optInt("like", 0)
                        )
                    )
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun likeVideo(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/archive/like",
                mapOf("aid" to aid.toString(), "like" to "1", "csrf" to authStorage.biliJct)
            ).use { resp ->
                val code = JSONObject(resp.body?.string().orEmpty()).optInt("code", -1)
                code == 0 || code == 65006
            }
        }.getOrDefault(false)
    }

    suspend fun coinVideo(aid: Long, multiply: Int = 1): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/coin/add",
                mapOf(
                    "aid" to aid.toString(),
                    "multiply" to multiply.toString(),
                    "select_like" to "1",
                    "csrf" to authStorage.biliJct
                )
            ).use { resp ->
                val code = JSONObject(resp.body?.string().orEmpty()).optInt("code", -1)
                code == 0 || code == 34005
            }
        }.getOrDefault(false)
    }

    suspend fun tripleVideo(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/archive/like/triple",
                mapOf("aid" to aid.toString(), "csrf" to authStorage.biliJct)
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.getOrDefault(false)
    }

    suspend fun reportHeartbeat(aid: Long, cid: Long, playedSec: Long) = withContext(Dispatchers.IO) {
        if (!authStorage.isLoggedIn() || aid <= 0L || cid <= 0L) return@withContext
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/click-interface/web/heartbeat",
                mapOf(
                    "aid" to aid.toString(),
                    "cid" to cid.toString(),
                    "played_time" to playedSec.toString(),
                    "csrf" to authStorage.biliJct
                )
            ).close()
        }
    }

    suspend fun fetchPlayStream(
        bvid: String,
        cid: Long,
        targetQn: Int,
        epId: Long = 0L
    ): PlayStreamInfo =
        withContext(Dispatchers.IO) {
            val params = mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "qn" to targetQn.toString(),
                "fnval" to "4048",
                "fnver" to "0",
                "fourk" to "1"
            )
            val url = if (epId > 0L) {
                "https://api.bilibili.com/pgc/player/web/playurl?ep_id=$epId&cid=$cid&qn=$targetQn&fnval=4048&fnver=0&fourk=1"
            } else {
                try {
                    "https://api.bilibili.com/x/player/wbi/playurl?${wbiSigner.signParams(params)}"
                } catch (_: Exception) {
                    "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=$targetQn&fnval=4048&fnver=0&fourk=1"
                }
            }
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw IllegalStateException("获取播放地址失败: ${root.optString("message")}")
                }
                val data = root.optJSONObject("data")
                    ?: root.optJSONObject("result")
                    ?: throw IllegalStateException("播放接口返回为空")
                val acceptQns = mutableListOf<Int>()
                val qArr = data.optJSONArray("accept_quality")
                if (qArr != null) {
                    for (i in 0 until qArr.length()) acceptQns.add(qArr.optInt(i))
                }

                val dash = data.optJSONObject("dash")
                if (dash != null) {
                    val videos = dash.optJSONArray("video")
                    val audios = dash.optJSONArray("audio")
                    if (videos != null && videos.length() > 0) {
                        val preferredCodec = authStorage.preferredCodecId
                        val canHevc = CodecHelper.supportsHevc()
                        val canAv1 = CodecHelper.supportsAv1()
                        val canDv = CodecHelper.supportsDolbyVision()
                        var bestVideo: JSONObject? = null
                        var bestScore = Long.MIN_VALUE
                        var bestBandwidth = -1L
                        val playableQns = linkedSetOf<Int>()

                        for (i in 0 until videos.length()) {
                            val v = videos.optJSONObject(i) ?: continue
                            val id = v.optInt("id", 0)
                            val codecId = v.optInt("codecid", 7)
                            val codecsStr = v.optString("codecs").lowercase()
                            val isDvStream = (id == 126) || codecsStr.startsWith("dvhe") || codecsStr.startsWith("dvh1")
                            val bw = v.optLong("bandwidth", 0L)

                            // Guard against unsupported hardware codecs to avoid black/purple screen
                            if (isDvStream && !canDv) continue
                            if (codecId == 13 && !canAv1) continue
                            if (codecId == 12 && !canHevc) continue
                            if (id > 0) playableQns.add(id)

                            val qnScore = if (id <= targetQn) id * 100L else (targetQn - (id - targetQn)) * 50L
                            val codecBonus = when {
                                isDvStream && targetQn == 126 -> 80L
                                codecId == preferredCodec -> 45L
                                codecId == 12 -> 30L
                                codecId == 7 -> 20L
                                else -> 10L
                            }
                            val score = qnScore + codecBonus
                            if (score > bestScore || (score == bestScore && bw > bestBandwidth)) {
                                bestScore = score
                                bestBandwidth = bw
                                bestVideo = v
                            }
                        }
                        if (bestVideo == null) bestVideo = videos.optJSONObject(0)

                        val videoUrls = collectStreamUrls(bestVideo)
                        val actualQn = bestVideo?.optInt("id", targetQn) ?: targetQn
                        val chosenCodecId = bestVideo?.optInt("codecid", 7) ?: 7
                        val chosenCodecs = bestVideo?.optString("codecs").orEmpty().lowercase()

                        // Pick best audio: Dolby Atmos/E-AC-3 -> Hi-Res FLAC -> highest-bandwidth AAC
                        val dolbyAudio = dash.optJSONObject("dolby")?.optJSONArray("audio")?.optJSONObject(0)
                        val flacAudio = dash.optJSONObject("flac")?.optJSONObject("audio")
                        var bestAac: JSONObject? = null
                        var bestAudioBw = -1L
                        if (audios != null) {
                            for (i in 0 until audios.length()) {
                                val a = audios.optJSONObject(i) ?: continue
                                val bw = a.optLong("bandwidth", 0L)
                                if (bw > bestAudioBw) {
                                    bestAudioBw = bw
                                    bestAac = a
                                }
                            }
                        }
                        val aacFallbackUrls = collectStreamUrls(bestAac ?: audios?.optJSONObject(0))
                        val chosenAudio = if (authStorage.preferDolbyAudio) {
                            when {
                                dolbyAudio != null && actualQn >= 125 -> dolbyAudio
                                flacAudio != null -> flacAudio
                                else -> bestAac ?: audios?.optJSONObject(0)
                            }
                        } else {
                            bestAac ?: audios?.optJSONObject(0)
                        }
                        val audioTracks = mutableListOf<com.bililitetv.model.AudioTrackOption>()
                        val dolbyUrls = collectStreamUrls(dolbyAudio)
                        if (dolbyUrls.isNotEmpty()) {
                            audioTracks.add(com.bililitetv.model.AudioTrackOption("杜比全景声 (E-AC-3)", dolbyUrls))
                        }
                        val flacUrls = collectStreamUrls(flacAudio)
                        if (flacUrls.isNotEmpty()) {
                            audioTracks.add(com.bililitetv.model.AudioTrackOption("Hi-Res 无损 (FLAC)", flacUrls))
                        }
                        if (aacFallbackUrls.isNotEmpty()) {
                            val bwKbps = (bestAudioBw / 1000L).coerceAtLeast(0L)
                            val aacLabel = if (bwKbps > 0L) "标准立体声 AAC (${bwKbps}k)" else "标准立体声 AAC"
                            audioTracks.add(com.bililitetv.model.AudioTrackOption(aacLabel, aacFallbackUrls))
                        }
                        val audioUrls = collectStreamUrls(chosenAudio)
                        val activeAudioIndex = audioTracks.indexOfFirst { it.urls == audioUrls }.coerceAtLeast(0)
                        val fallbackAudioUrls = if (chosenAudio !== bestAac && aacFallbackUrls.isNotEmpty()) {
                            aacFallbackUrls
                        } else {
                            emptyList()
                        }

                        val codecTag = when {
                            chosenCodecs.startsWith("dvhe") || chosenCodecs.startsWith("dvh1") || actualQn == 126 -> "DV"
                            chosenCodecId == 13 -> "AV1"
                            chosenCodecId == 12 -> "HEVC"
                            else -> "AVC"
                        }
                        val audioTag = when {
                            chosenAudio != null && chosenAudio === dolbyAudio -> " · 杜比音效"
                            chosenAudio != null && chosenAudio === flacAudio -> " · Hi-Res"
                            else -> ""
                        }
                        val displayLabel = "${AuthStorage.qnToLabel(actualQn)} · $codecTag$audioTag"

                        if (videoUrls.isNotEmpty()) {
                            return@withContext PlayStreamInfo(
                                videoUrls = videoUrls,
                                audioUrls = audioUrls,
                                fallbackAudioUrls = fallbackAudioUrls,
                                qualityLabel = displayLabel,
                                actualQn = actualQn,
                                availableQns = (if (playableQns.isNotEmpty()) playableQns.toList() else acceptQns).distinct().sortedDescending(),
                                isDash = true,
                                audioTracks = audioTracks,
                                activeAudioIndex = activeAudioIndex
                            )
                        }
                    }
                }

                val durl = data.optJSONArray("durl")?.optJSONObject(0)
                val fallbackUrl = durl?.optString("url").orEmpty()
                if (fallbackUrl.isNotBlank()) {
                    val q = data.optInt("quality", targetQn)
                    return@withContext PlayStreamInfo(
                        videoUrls = listOf(fallbackUrl),
                        audioUrls = emptyList(),
                        qualityLabel = AuthStorage.qnToLabel(q),
                        actualQn = q,
                        availableQns = acceptQns.distinct().sortedDescending(),
                        isDash = false
                    )
                }
                throw IllegalStateException("未解析到可用视频流")
            }
        }

    private fun collectStreamUrls(obj: JSONObject?): List<String> {
        if (obj == null) return emptyList()
        val list = mutableListOf<String>()
        val base = obj.optString("baseUrl").ifBlank { obj.optString("base_url") }
        if (base.isNotBlank()) list.add(base)
        val backups = obj.optJSONArray("backupUrl") ?: obj.optJSONArray("backup_url")
        if (backups != null) {
            for (i in 0 until backups.length()) {
                val u = backups.optString(i)
                if (u.isNotBlank() && !list.contains(u)) list.add(u)
            }
        }
        return list
    }

    /**
     * Fetch 6-minute segmented Protobuf danmaku (/x/v2/dm/web/seg.so), with XML fallback for seg 1.
     */
    suspend fun fetchSegmentedDanmaku(aid: Long, cid: Long, segmentIndex: Int): List<DanmakuItem> =
        withContext(Dispatchers.IO) {
            val protoResult = runCatching {
                val params = mapOf(
                    "type" to "1",
                    "oid" to cid.toString(),
                    "pid" to aid.toString(),
                    "segment_index" to segmentIndex.toString()
                )
                val url = "https://api.bilibili.com/x/v2/dm/wbi/web/seg.so?${wbiSigner.signParams(params)}"
                httpClient.get(url).use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else ProtobufDanmakuParser.parseSegment(resp.body?.bytes() ?: ByteArray(0))
                }
            }.getOrDefault(emptyList())

            if (protoResult.isNotEmpty() || segmentIndex > 1) return@withContext protoResult
            fetchDanmakuXml(cid)
        }

    suspend fun fetchDanmakuXml(cid: Long): List<DanmakuItem> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://comment.bilibili.com/$cid.xml"
            httpClient.get(url).use { resp ->
                val rawBytes = resp.body?.bytes() ?: return@use emptyList()
                val xmlText = decompressDanmakuBytes(rawBytes)
                parseDanmakuXml(xmlText)
            }
        }.getOrDefault(emptyList())
    }

    private fun decompressDanmakuBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val preview = String(bytes, 0, bytes.size.coerceAtMost(32), Charsets.UTF_8).trimStart()
        if (preview.startsWith("<")) return String(bytes, Charsets.UTF_8)

        // Try GZIP first if magic bytes match
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).readText()
        }

        // Bilibili comment.bilibili.com typically uses raw deflate (nowrap = true)
        return runCatching { inflateBytes(bytes, nowrap = true) }
            .recoverCatching { inflateBytes(bytes, nowrap = false) }
            .getOrDefault(String(bytes, Charsets.UTF_8))
    }

    private fun inflateBytes(bytes: ByteArray, nowrap: Boolean): String {
        val inflater = Inflater(nowrap)
        try {
            inflater.setInput(bytes)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, count)
                }
            }
            return out.toString("UTF-8")
        } finally {
            inflater.end()
        }
    }

    private fun parseDanmakuXml(xmlText: String): List<DanmakuItem> {
        val list = mutableListOf<DanmakuItem>()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xmlText))
        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            if (eventType == XmlPullParser.START_TAG && parser.name == "d") {
                val pAttr = parser.getAttributeValue(null, "p").orEmpty()
                val text = parser.nextText().trim()
                val parts = pAttr.split(",")
                if (parts.size >= 4 && text.isNotBlank()) {
                    val timeSec = parts[0].toDoubleOrNull() ?: 0.0
                    val mode = parts[1].toIntOrNull() ?: 1
                    val rgb = parts[3].toIntOrNull() ?: 0xFFFFFF
                    list.add(DanmakuItem(timeSec, mode, (0xFF000000.toInt() or rgb), text))
                }
            }
            eventType = parser.next()
        }
        return list.sortedBy { it.timeSec }
    }

    suspend fun generateQrCode(): QrCodeData = withContext(Dispatchers.IO) {
        val url = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
        httpClient.get(url).use { resp ->
            val data = JSONObject(resp.body?.string().orEmpty()).getJSONObject("data")
            QrCodeData(data.getString("url"), data.getString("qrcode_key"))
        }
    }

    suspend fun pollQrCode(qrcodeKey: String): QrPollResult = withContext(Dispatchers.IO) {
        val url = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$qrcodeKey"
        httpClient.get(url).use { resp ->
            val setCookies = resp.headers("Set-Cookie")
            val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                ?: return@withContext QrPollResult(QrPollState.ERROR, "登录响应异常")

            return@withContext when (data.optInt("code", -1)) {
                0 -> {
                    extractAndSaveCookies(setCookies, data.optString("url"))
                    fetchAndSaveUserProfile()
                    QrPollResult(QrPollState.SUCCESS, "登录成功！")
                }
                86101 -> QrPollResult(QrPollState.WAITING_SCAN, "等待手机扫码…")
                86090 -> QrPollResult(QrPollState.SCANNED_WAITING_CONFIRM, "已扫码，请在手机上确认登录")
                86038 -> QrPollResult(QrPollState.EXPIRED, "二维码已失效，请刷新")
                else -> QrPollResult(QrPollState.ERROR, data.optString("message", "未知状态"))
            }
        }
    }

    private fun fetchAndSaveUserProfile() {
        runCatching {
            httpClient.get("https://api.bilibili.com/x/web-interface/nav").use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use
                val uname = data.optString("uname").ifBlank { "UID_${authStorage.dedeUserId.takeLast(4)}" }
                authStorage.userName = uname
                if (authStorage.isLoggedIn()) {
                    authStorage.saveAccountToList(
                        SavedAccount(
                            uid = authStorage.dedeUserId,
                            uname = uname,
                            sessdata = authStorage.sessdata,
                            biliJct = authStorage.biliJct
                        )
                    )
                }
            }
        }
    }

    private fun extractAndSaveCookies(setCookieHeaders: List<String>, callbackUrl: String) {
        for (header in setCookieHeaders) {
            val pair = header.substringBefore(';').trim()
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            when (key) {
                "SESSDATA" -> authStorage.sessdata = value
                "bili_jct" -> authStorage.biliJct = value
                "DedeUserID" -> authStorage.dedeUserId = value
            }
        }
        if (!authStorage.isLoggedIn() && callbackUrl.contains("?")) {
            val query = callbackUrl.substringAfter("?")
            for (part in query.split("&")) {
                val eqIdx = part.indexOf('=')
                if (eqIdx <= 0) continue
                val key = part.substring(0, eqIdx)
                val value = runCatching { URLDecoder.decode(part.substring(eqIdx + 1), "UTF-8") }.getOrDefault(part.substring(eqIdx + 1))
                when (key) {
                    "SESSDATA" -> authStorage.sessdata = value
                    "bili_jct" -> authStorage.biliJct = value
                    "DedeUserID" -> authStorage.dedeUserId = value
                }
            }
        }
    }


    suspend fun fetchCommentsPage(aid: Long, nextCursor: Int = 0, sortMode: Int = 3): CommentPageResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val params = mapOf(
                    "oid" to aid.toString(),
                    "type" to "1",
                    "mode" to sortMode.toString(),
                    "next" to nextCursor.toString()
                )
                val url = try {
                    "https://api.bilibili.com/x/v2/reply/wbi/main?${wbiSigner.signParams(params)}"
                } catch (_: Exception) {
                    "https://api.bilibili.com/x/v2/reply/main?oid=$aid&type=1&mode=$sortMode&next=$nextCursor"
                }
                httpClient.get(url).use { resp ->
                    val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                        ?: return@use CommentPageResult(emptyList(), nextCursor, true)
                    val cursor = data.optJSONObject("cursor")
                    val out = mutableListOf<CommentItem>()
                    if (nextCursor == 0) {
                        val topArr = data.optJSONArray("top_replies")
                        if (topArr != null) {
                            for (i in 0 until topArr.length()) {
                                topArr.optJSONObject(i)?.let { out.add(parseCommentObj(it, isTop = true)) }
                            }
                        }
                        data.optJSONObject("top")?.optJSONObject("upper")?.let { upper ->
                            if (out.none { it.rpid == upper.optLong("rpid", -1L) }) {
                                out.add(0, parseCommentObj(upper, isTop = true))
                            }
                        }
                    }
                    val arr = data.optJSONArray("replies")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val parsed = parseCommentObj(obj, isTop = false)
                            if (out.none { it.rpid == parsed.rpid }) out.add(parsed)
                        }
                    }
                    CommentPageResult(
                        items = out,
                        nextCursor = cursor?.optInt("next", nextCursor + 1) ?: (nextCursor + 1),
                        isEnd = cursor?.optBoolean("is_end", out.isEmpty()) ?: out.isEmpty()
                    )
                }
            }.getOrDefault(CommentPageResult(emptyList(), nextCursor, true))
        }

    suspend fun fetchSubReplies(aid: Long, rootRpid: Long, page: Int = 1): List<CommentItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://api.bilibili.com/x/v2/reply/reply?type=1&oid=$aid&root=$rootRpid&pn=$page&ps=15"
                httpClient.get(url).use { resp ->
                    val arr = JSONObject(resp.body?.string().orEmpty())
                        .optJSONObject("data")
                        ?.optJSONArray("replies") ?: return@use emptyList()
                    val out = mutableListOf<CommentItem>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        out.add(parseCommentObj(obj, isTop = false, parsePreviews = false))
                    }
                    out
                }
            }.getOrDefault(emptyList())
        }

    suspend fun likeComment(aid: Long, rpid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/v2/reply/action",
                mapOf(
                    "type" to "1",
                    "oid" to aid.toString(),
                    "rpid" to rpid.toString(),
                    "action" to "1",
                    "csrf" to authStorage.biliJct
                )
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.getOrDefault(false)
    }

    suspend fun sendDanmaku(aid: Long, cid: Long, msg: String, progressMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (authStorage.biliJct.isBlank() || msg.isBlank()) return@withContext false
            runCatching {
                httpClient.postForm(
                    "https://api.bilibili.com/x/v2/dm/post",
                    mapOf(
                        "type" to "1",
                        "oid" to cid.toString(),
                        "aid" to aid.toString(),
                        "msg" to msg,
                        "progress" to progressMs.coerceAtLeast(0L).toString(),
                        "color" to "16777215",
                        "fontsize" to "25",
                        "pool" to "0",
                        "mode" to "1",
                        "csrf" to authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.getOrDefault(false)
        }

    suspend fun addVideoToFavFolder(aid: Long, folderId: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (authStorage.biliJct.isBlank()) return@withContext false
            runCatching {
                httpClient.postForm(
                    "https://api.bilibili.com/x/v3/fav/resource/deal",
                    mapOf(
                        "rid" to aid.toString(),
                        "type" to "2",
                        "add_media_ids" to folderId.toString(),
                        "csrf" to authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.getOrDefault(false)
        }

    suspend fun checkFollowing(mid: Long): Boolean = withContext(Dispatchers.IO) {
        if (!authStorage.isLoggedIn() || mid <= 0L) return@withContext false
        runCatching {
            httpClient.get("https://api.bilibili.com/x/relation?fid=$mid").use { resp ->
                val attr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")?.optInt("attribute", 0) ?: 0
                attr == 2 || attr == 6
            }
        }.getOrDefault(false)
    }

    suspend fun modifyFollow(mid: Long, follow: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank() || mid <= 0L) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/relation/modify",
                mapOf(
                    "fid" to mid.toString(),
                    "act" to if (follow) "1" else "2",
                    "re_src" to "11",
                    "csrf" to authStorage.biliJct
                )
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.getOrDefault(false)
    }

    suspend fun fetchUpSpaceVideos(mid: Long, page: Int = 1, order: String = "pubdate"): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val params = mapOf(
                "mid" to mid.toString(),
                "pn" to page.toString(),
                "ps" to "20",
                "order" to order
            )
            val url = "https://api.bilibili.com/x/space/wbi/arc/search?${wbiSigner.signParams(params)}"
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                if (root.optInt("code", -1) != 0) {
                    throw IllegalStateException(root.optString("message").ifBlank { "获取 UP 主投稿失败" })
                }
                val arr = root
                    .optJSONObject("data")
                    ?.optJSONObject("list")
                    ?.optJSONArray("vlist") ?: return@withContext emptyList()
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
                            coverUrl = normalizeUrl(obj.optString("pic")),
                            author = obj.optString("author"),
                            upMid = mid,
                            durationSec = parseDurationText(obj.optString("length")),
                            viewCount = obj.optLong("play", 0L)
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchLiveRooms(followedOnly: Boolean, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = if (followedOnly) {
                "https://api.live.bilibili.com/xlive/web-ucenter/user/following?page=$page&page_size=20"
            } else {
                "https://api.live.bilibili.com/xlive/web-interface/v1/second/getUserRecommend?platform=web&page_size=20&page=$page"
            }
            httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (followedOnly && obj.optInt("live_status", 1) != 1) continue
                    val roomId = obj.optLong("roomid", 0L).takeIf { it > 0L }
                        ?: obj.optLong("room_id", 0L)
                    if (roomId <= 0L) continue
                    val cover = obj.optString("cover").ifBlank { obj.optString("user_cover") }.ifBlank { obj.optString("system_cover") }.ifBlank { obj.optString("face") }
                    out.add(
                        VideoItem(
                            bvid = "LIVE_$roomId",
                            aid = 0L,
                            cid = 0L,
                            title = "[直播] ${obj.optString("title")}",
                            coverUrl = normalizeUrl(cover),
                            author = obj.optString("uname"),
                            durationSec = 0,
                            viewCount = obj.optLong("online", 0L),
                            roomId = roomId,
                            upMid = obj.optLong("uid", 0L),
                            avatarUrl = normalizeUrl(obj.optString("face"))
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchLiveHlsUrl(roomId: Long): String = withContext(Dispatchers.IO) {
        val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
            "?room_id=$roomId&protocol=0,1&format=0,1,2&codec=0,1&qn=10000&platform=web"
        httpClient.get(url).use { resp ->
            val streams = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")
                ?.optJSONObject("playurl_info")
                ?.optJSONObject("playurl")
                ?.optJSONArray("stream") ?: throw IllegalStateException("未获取到直播流")

            // Prefer http_hls protocol
            var fallbackUrl = ""
            for (i in 0 until streams.length()) {
                val s = streams.optJSONObject(i) ?: continue
                val proto = s.optString("protocol_name")
                val formats = s.optJSONArray("format") ?: continue
                for (j in 0 until formats.length()) {
                    val f = formats.optJSONObject(j) ?: continue
                    val codecs = f.optJSONArray("codec") ?: continue
                    val c = codecs.optJSONObject(0) ?: continue
                    val baseUrl = c.optString("base_url")
                    val info = c.optJSONArray("url_info")?.optJSONObject(0) ?: continue
                    val fullUrl = info.optString("host") + baseUrl + info.optString("extra")
                    if (proto == "http_hls" && fullUrl.contains(".m3u8")) {
                        return@withContext fullUrl
                    }
                    if (fallbackUrl.isBlank()) fallbackUrl = fullUrl
                }
            }
            if (fallbackUrl.isNotBlank()) return@withContext fallbackUrl
            throw IllegalStateException("该直播间暂无可用播放地址")
        }
    }

    suspend fun fetchFollowBangumi(page: Int = 1, followType: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val uid = authStorage.dedeUserId
        if (uid.isBlank()) throw AuthExpiredException("请先扫码登录以查看追番/追剧列表")
        val url = "https://api.bilibili.com/x/space/bangumi/follow/list?type=$followType&vmid=$uid&pn=$page&ps=20"
        httpClient.get(url).use { resp ->
            val arr = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")
                ?.optJSONArray("list") ?: return@withContext emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val seasonId = obj.optLong("season_id", 0L)
                if (seasonId <= 0L) continue
                out.add(
                    VideoItem(
                        bvid = "SS_$seasonId",
                        aid = 0L,
                        cid = 0L,
                        title = obj.optString("title"),
                        coverUrl = normalizeUrl(obj.optString("cover")),
                        author = obj.optString("progress").ifBlank {
                            obj.optJSONObject("new_ep")?.optString("index_show").orEmpty()
                        },
                        durationSec = 0,
                        viewCount = 0L,
                        seasonId = seasonId
                    )
                )
            }
            out
        }
    }


    // seasonType: 1=番剧, 2=电影, 3=纪录片, 5=电视剧, 7=综艺
    suspend fun fetchFollowings(page: Int = 1, pageSize: Int = 20): List<VideoItem> = withContext(Dispatchers.IO) {
        val uid = authStorage.dedeUserId.toLongOrNull() ?: return@withContext emptyList()
        val url = "https://api.bilibili.com/x/relation/followings" +
            "?vmid=$uid&pn=$page&ps=$pageSize&order=desc&order_type=attention"
        httpClient.get(url).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("关注列表加载失败 HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")
                ?.optJSONArray("list") ?: return@use emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val mid = obj.optLong("mid", 0L)
                if (mid <= 0L) continue
                val face = normalizeUrl(obj.optString("face"))
                val badge = if (obj.optInt("special", 0) == 1) "特别关注" else "已关注"
                out.add(
                    VideoItem(
                        bvid = "up_$mid",
                        aid = 0L,
                        cid = 0L,
                        title = obj.optString("uname"),
                        coverUrl = face,
                        author = obj.optString("sign").ifBlank { "点击查看 TA 的全部投稿" },
                        durationSec = 0,
                        viewCount = 0L,
                        upMid = mid,
                        avatarUrl = face,
                        recommendReason = badge
                    )
                )
            }
            out
        }
    }

    suspend fun fetchPgcIndex(seasonType: Int, page: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/pgc/season/index/result" +
            "?season_type=$seasonType&st=$seasonType&order=2&sort=0&page=$page&pagesize=20&type=1"
        httpClient.get(url).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("影视片库加载失败 HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")
                ?.optJSONArray("list") ?: return@use emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val sid = obj.optLong("season_id", 0L)
                if (sid <= 0L) continue
                val badge = obj.optString("badge").ifBlank { obj.optString("index_show") }
                out.add(
                    VideoItem(
                        bvid = "ss$sid",
                        aid = 0L,
                        cid = 0L,
                        title = obj.optString("title"),
                        coverUrl = normalizeUrl(obj.optString("cover")),
                        author = obj.optString("index_show").ifBlank { "大会员影视" },
                        durationSec = 0,
                        viewCount = 0L,
                        seasonId = sid,
                        recommendReason = badge
                    )
                )
            }
            out
        }
    }

    suspend fun fetchBangumiEpisodes(seasonId: Long): List<BangumiEpisode> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/pgc/view/web/season?season_id=$seasonId"
            httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("result")
                    ?.optJSONArray("episodes") ?: return@withContext emptyList()
                val out = mutableListOf<BangumiEpisode>()
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    val bvid = ep.optString("bvid")
                    val cid = ep.optLong("cid", 0L)
                    if (bvid.isBlank() || cid <= 0L) continue
                    val title = ep.optString("share_copy").ifBlank {
                        "第${ep.optString("title")}话 ${ep.optString("long_title")}".trim()
                    }
                    out.add(
                        BangumiEpisode(
                            epId = ep.optLong("id", 0L),
                            aid = ep.optLong("aid", 0L),
                            bvid = bvid,
                            cid = cid,
                            title = title
                        )
                    )
                }
                out
            }
        }

    suspend fun addToView(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/toview/add",
                mapOf("aid" to aid.toString(), "csrf" to authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.getOrDefault(false)
    }

    suspend fun removeFromToView(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/toview/del",
                mapOf("aid" to aid.toString(), "csrf" to authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.getOrDefault(false)
    }

    suspend fun deleteHistoryItem(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        runCatching {
            httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/delete",
                mapOf("kid" to "archive_$aid", "csrf" to authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.getOrDefault(false)
    }

    suspend fun fetchVideoshot(bvid: String): VideoshotMeta? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://api.bilibili.com/x/player/videoshot?bvid=$bvid&index=1"
            httpClient.get(url).use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                val imgArr = data.optJSONArray("image") ?: return@use null
                val idxArr = data.optJSONArray("index") ?: return@use null
                val urls = mutableListOf<String>()
                for (i in 0 until imgArr.length()) {
                    val u = normalizeUrl(imgArr.optString(i))
                    if (u.isNotBlank()) urls.add(u)
                }
                val ts = IntArray(idxArr.length()) { i -> idxArr.optInt(i, 0) }
                VideoshotMeta(
                    imageUrls = urls,
                    xLen = data.optInt("img_x_len", 10),
                    yLen = data.optInt("img_y_len", 10),
                    xSize = data.optInt("img_x_size", 160),
                    ySize = data.optInt("img_y_size", 90),
                    timestampsSec = ts
                )
            }
        }.getOrNull()
    }

    suspend fun fetchLiveDanmuInfo(roomId: Long): LiveDanmuInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val query = wbiSigner.signParams(mapOf("id" to roomId.toString(), "type" to "0"))
            val url = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$query"
            httpClient.get(url).use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                val token = data.optString("token")
                val hostObj = data.optJSONArray("host_list")?.optJSONObject(0)
                val host = hostObj?.optString("host").orEmpty().ifBlank { "broadcastlv.chat.bilibili.com" }
                val wssPort = hostObj?.optInt("wss_port", 443) ?: 443
                LiveDanmuInfo(wsUrl = "wss://$host:$wssPort/sub", token = token)
            }
        }.getOrNull()
    }

    
    suspend fun fetchPlayerMeta(bvid: String, cid: Long): PlayerMeta = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext PlayerMeta(emptyList(), emptyList())
        val query = wbiSigner.signParams(mapOf("bvid" to bvid, "cid" to cid.toString()))
        val url = "https://api.bilibili.com/x/player/wbi/v2?$query"
        runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use PlayerMeta(emptyList(), emptyList())
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?: return@use PlayerMeta(emptyList(), emptyList())

                val subArr = data.optJSONObject("subtitle")?.optJSONArray("subtitles")
                val subs = mutableListOf<SubtitleTrack>()
                if (subArr != null) {
                    for (i in 0 until subArr.length()) {
                        val o = subArr.optJSONObject(i) ?: continue
                        val sUrl = o.optString("subtitle_url")
                        if (sUrl.isNotBlank()) {
                            subs.add(
                                SubtitleTrack(
                                    lang = o.optString("lan"),
                                    langDoc = o.optString("lan_doc").ifBlank { o.optString("lan") },
                                    url = normalizeUrl(sUrl)
                                )
                            )
                        }
                    }
                }

                val vpArr = data.optJSONArray("view_points")
                val chapters = mutableListOf<VideoChapter>()
                if (vpArr != null) {
                    for (i in 0 until vpArr.length()) {
                        val o = vpArr.optJSONObject(i) ?: continue
                        val content = o.optString("content").trim()
                        if (content.isNotBlank()) {
                            chapters.add(
                                VideoChapter(
                                    title = content,
                                    fromSec = o.optInt("from"),
                                    toSec = o.optInt("to")
                                )
                            )
                        }
                    }
                }
                PlayerMeta(
                    subtitles = subs,
                    chapters = chapters,
                    lastPlayTimeMs = data.optLong("last_play_time", 0L),
                    lastPlayCid = data.optLong("last_play_cid", 0L)
                )
            }
        }.getOrDefault(PlayerMeta(emptyList(), emptyList()))
    }

    suspend fun fetchOnlineTotal(bvid: String, cid: Long): String = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext ""
        val url = "https://api.bilibili.com/x/player/online/total?bvid=$bvid&cid=$cid"
        runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use ""
                JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")?.optString("total").orEmpty()
            }
        }.getOrDefault("")
    }

    suspend fun fetchCloudDanmakuFilters(): List<String> = withContext(Dispatchers.IO) {
        if (!authStorage.isLoggedIn()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/dm/filter/user"
        runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONObject("data")
                    ?.optJSONArray("rule") ?: return@use emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optInt("type") == 0) {
                        val kw = o.optString("filter").trim()
                        if (kw.isNotBlank()) out.add(kw)
                    }
                }
                out
            }
        }.getOrDefault(emptyList())
    }

    suspend fun fetchPartitionVideos(rid: Int, page: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/x/web-interface/dynamic/region?rid=$rid&ps=20&pn=$page"
        httpClient.get(url).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("分区请求失败 HTTP ${resp.code}")
            val root = JSONObject(resp.body?.string().orEmpty())
            val arr = root.optJSONObject("data")?.optJSONArray("archives") ?: return@use emptyList()
            val list = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val bvid = o.optString("bvid")
                if (bvid.isBlank()) continue
                val owner = o.optJSONObject("owner")
                val stat = o.optJSONObject("stat")
                list.add(
                    VideoItem(
                        bvid = bvid,
                        aid = o.optLong("aid"),
                        cid = o.optLong("cid"),
                        title = o.optString("title"),
                        coverUrl = normalizeUrl(o.optString("pic")),
                        author = owner?.optString("name").orEmpty(),
                        durationSec = o.optInt("duration"),
                        viewCount = stat?.optLong("view") ?: 0L,
                        upMid = owner?.optLong("mid") ?: 0L,
                        avatarUrl = normalizeUrl(owner?.optString("face").orEmpty())
                    )
                )
            }
            list
        }
    }

    suspend fun fetchSearchSuggest(term: String): List<String> = withContext(Dispatchers.IO) {
        if (term.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(term, "UTF-8")
        val url = "https://s.search.bilibili.com/main/suggest?term=$encoded&main_ver=v1"
        runCatching {
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val root = JSONObject(resp.body?.string().orEmpty())
                val tagArr = root.optJSONObject("result")?.optJSONArray("tag") ?: return@use emptyList()
                (0 until tagArr.length()).mapNotNull { idx ->
                    tagArr.optJSONObject(idx)?.optString("value")?.takeIf(String::isNotBlank)
                }.take(8)
            }
        }.getOrDefault(emptyList())
    }

    suspend fun searchByType(keyword: String, searchType: String, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            if (searchType == "video") return@withContext searchVideos(keyword, page)
            val query = wbiSigner.signParams(
                mapOf(
                    "search_type" to searchType,
                    "keyword" to keyword,
                    "page" to page.toString()
                )
            )
            val url = "https://api.bilibili.com/x/web-interface/wbi/search/type?$query"
            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("搜索失败 HTTP ${resp.code}")
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?: return@use emptyList()
                val arr = if (searchType == "live_room") {
                    data.optJSONObject("result")?.optJSONArray("live_room") ?: data.optJSONArray("result")
                } else {
                    data.optJSONArray("result")
                } ?: return@use emptyList()

                val list = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    when (searchType) {
                        "media_bangumi", "media_ft" -> {
                            val sid = o.optLong("season_id")
                            if (sid <= 0L) continue
                            val title = unescapeHtml(o.optString("title").replace(Regex("<.*?>"), ""))
                            list.add(
                                VideoItem(
                                    bvid = "ss$sid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = title,
                                    coverUrl = normalizeUrl(o.optString("cover")),
                                    author = o.optString("areas").ifBlank { "番剧" },
                                    durationSec = 0,
                                    viewCount = 0L,
                                    seasonId = sid
                                )
                            )
                        }
                        "bili_user" -> {
                            val mid = o.optLong("mid")
                            if (mid <= 0L) continue
                            val uname = unescapeHtml(o.optString("uname"))
                            list.add(
                                VideoItem(
                                    bvid = "up_$mid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = uname,
                                    coverUrl = normalizeUrl(o.optString("upic")),
                                    author = "UP 主 · 粉丝 ${o.optLong("fans")}",
                                    durationSec = 0,
                                    viewCount = o.optLong("fans"),
                                    upMid = mid,
                                    avatarUrl = normalizeUrl(o.optString("upic"))
                                )
                            )
                        }
                        "live_room" -> {
                            val rid = o.optLong("roomid")
                            if (rid <= 0L) continue
                            val title = unescapeHtml(o.optString("title").replace(Regex("<.*?>"), ""))
                            list.add(
                                VideoItem(
                                    bvid = "live_$rid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = title,
                                    coverUrl = normalizeUrl(o.optString("user_cover").ifBlank { o.optString("cover") }),
                                    author = o.optString("uname"),
                                    durationSec = 0,
                                    viewCount = o.optLong("online"),
                                    roomId = rid,
                                    upMid = o.optLong("uid"),
                                    avatarUrl = normalizeUrl(o.optString("uface"))
                                )
                            )
                        }
                    }
                }
                list
            }
        }

    suspend fun fetchLiveStreamInfo(roomId: Long, targetQn: Int = 10000): LiveStreamInfo =
        withContext(Dispatchers.IO) {
            val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
                "?room_id=$roomId&no_playurl=0&mask=1&qn=$targetQn&platform=web&protocol=0,1&format=0,1,2&codec=0,1,2"
            var resolvedUrl = ""
            var actualQn = targetQn
            var uid = 0L
            val qns = linkedSetOf<Int>()

            httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("直播流获取失败 HTTP ${resp.code}")
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?: throw IllegalStateException("直播间数据为空")
                uid = data.optLong("uid")
                val playurl = data.optJSONObject("playurl_info")?.optJSONObject("playurl")
                val qnDesc = playurl?.optJSONArray("g_qn_desc")
                if (qnDesc != null) {
                    for (i in 0 until qnDesc.length()) {
                        val q = qnDesc.optJSONObject(i)?.optInt("qn") ?: 0
                        if (q > 0) qns.add(q)
                    }
                }
                val streams = playurl?.optJSONArray("stream")
                if (streams != null) {
                    outer@ for (i in 0 until streams.length()) {
                        val formats = streams.optJSONObject(i)?.optJSONArray("format") ?: continue
                        for (j in 0 until formats.length()) {
                            val codecs = formats.optJSONObject(j)?.optJSONArray("codec") ?: continue
                            for (k in 0 until codecs.length()) {
                                val c = codecs.optJSONObject(k) ?: continue
                                val baseUrl = c.optString("base_url")
                                val accept = c.optJSONArray("accept_qn")
                                if (accept != null) {
                                    for (a in 0 until accept.length()) {
                                        val q = accept.optInt(a)
                                        if (q > 0) qns.add(q)
                                    }
                                }
                                val infos = c.optJSONArray("url_info") ?: continue
                                if (baseUrl.isNotBlank() && infos.length() > 0) {
                                    val ui = infos.getJSONObject(0)
                                    resolvedUrl = "${ui.optString("host")}$baseUrl${ui.optString("extra")}"
                                    actualQn = c.optInt("current_qn", targetQn)
                                    break@outer
                                }
                            }
                        }
                    }
                }
            }
            if (resolvedUrl.isBlank()) resolvedUrl = fetchLiveHlsUrl(roomId)

            var title = ""
            var uname = ""
            runCatching {
                httpClient.get("https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom?room_id=$roomId").use { r ->
                    if (r.isSuccessful) {
                        val d = JSONObject(r.body?.string().orEmpty()).optJSONObject("data")
                        val ri = d?.optJSONObject("room_info")
                        val ai = d?.optJSONObject("anchor_info")?.optJSONObject("base_info")
                        if (uid <= 0L) uid = ri?.optLong("uid") ?: 0L
                        title = ri?.optString("title").orEmpty()
                        uname = ai?.optString("uname").orEmpty()
                    }
                }
            }

            LiveStreamInfo(
                url = resolvedUrl,
                currentQn = actualQn,
                availableQns = qns.sortedDescending(),
                uid = uid,
                uname = uname,
                title = title
            )
        }

    
    private fun parseCommentObj(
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
        return CommentItem(
            rpid = obj.optLong("rpid", 0L),
            author = obj.optJSONObject("member")?.optString("uname").orEmpty(),
            content = contentObj?.optString("message").orEmpty(),
            likes = obj.optInt("like", 0),
            replyCount = obj.optInt("rcount", 0),
            isTop = isTop,
            upLiked = obj.optJSONObject("up_action")?.optBoolean("like", false) == true,
            ctimeSec = obj.optLong("ctime", 0L),
            images = pics,
            previewReplies = previews
        )
    }

    private fun parseUgcSeasonEpisodes(ugcSeason: JSONObject?): List<BangumiEpisode> {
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
                out.add(
                    BangumiEpisode(
                        epId = 0L,
                        aid = ep.optLong("aid"),
                        bvid = bvid,
                        cid = cid,
                        title = ep.optString("title").ifBlank { "第 ${out.size + 1} 集" }
                    )
                )
            }
        }
        return out
    }

    private fun unescapeHtml(raw: String): String = raw
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")

    private fun normalizeUrl(raw: String): String = when {
        raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
        raw.startsWith("//") -> "https:$raw"
        else -> raw
    }

    private fun parseDurationText(text: String): Int {
        val parts = text.split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            2 -> parts[0] * 60 + parts[1]
            else -> 0
        }
    }

    private fun parseChineseCount(text: String): Long {
        if (text.endsWith("万")) {
            return ((text.removeSuffix("万").toDoubleOrNull() ?: 0.0) * 10_000).toLong()
        }
        if (text.endsWith("亿")) {
            return ((text.removeSuffix("亿").toDoubleOrNull() ?: 0.0) * 100_000_000).toLong()
        }
        return text.toLongOrNull() ?: 0L
    }
}
