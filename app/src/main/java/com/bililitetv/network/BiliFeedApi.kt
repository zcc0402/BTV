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
 * Recommendations, popular, partitions, dynamics, search, history, favorites, and bangumi APIs.
 */
class BiliFeedApi(private val core: BiliApiCore) {

    suspend fun fetchWebRecommendations(
        freshIdx: Int = 1,
        freshIdx1h: Int = freshIdx,
        pageSize: Int = 16,
        fetchRow: Int = 1,
        lastShowlist: String = ""
    ): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val baseParams = linkedMapOf(
                "fresh_type" to "4",
                "feed_version" to "V8",
                "homepage_ver" to "1",
                "web_location" to "1430650",
                "brush" to freshIdx.toString(),
                "fresh_idx" to freshIdx.toString(),
                "fresh_idx_1h" to freshIdx1h.toString(),
                "fetch_row" to fetchRow.coerceAtLeast(1).toString(),
                "ps" to pageSize.toString(),
                "y_num" to "4"
            ).apply {
                if (lastShowlist.isNotBlank()) put("last_showlist", lastShowlist)
            }
            var root = JSONObject()
            for (attempt in 0..1) {
                val url = try {
                    "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd?${core.wbiSigner.signParams(baseParams)}"
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    val q = baseParams.entries.joinToString("&") { "${it.key}=${it.value}" }
                    "https://api.bilibili.com/x/web-interface/index/top/feed/rcmd?$q"
                }
                root = core.httpClient.get(url).use { resp ->
                    JSONObject(resp.body?.string().orEmpty())
                }
                val code = root.optInt("code", -1)
                if (code == 0) break
                if (attempt == 0 && WbiSigner.isWbiRetryableCode(code)) {
                    core.wbiSigner.invalidate()
                    continue
                }
                throw IllegalStateException("推荐接口错误: ${root.optString("message")}")
            }
            run {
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
                            coverUrl = core.normalizeUrl(obj.optString("pic")),
                            author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                            upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = core.normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty()),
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
            core.httpClient.get(url).use { resp ->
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
                            coverUrl = core.normalizeUrl(obj.optString("pic")),
                            author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                            upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = core.normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    private fun parseVideoListArray(arr: org.json.JSONArray?): List<VideoItem> {
        if (arr == null) return emptyList()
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
                    title = core.unescapeHtml(o.optString("title")),
                    coverUrl = core.normalizeUrl(o.optString("pic")),
                    author = owner?.optString("name").orEmpty(),
                    durationSec = o.optInt("duration"),
                    viewCount = stat?.optLong("view") ?: 0L,
                    upMid = owner?.optLong("mid") ?: 0L,
                    avatarUrl = core.normalizeUrl(owner?.optString("face").orEmpty())
                )
            )
        }
        return list
    }

    suspend fun fetchPartitionVideos(rid: Int, page: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val candidates = buildList<Pair<String, String>> {
            if (page == 1) {
                add("https://api.bilibili.com/x/web-interface/ranking/v2?rid=$rid&type=all" to "list")
            }
            add("https://api.bilibili.com/x/web-interface/dynamic/region?rid=$rid&ps=20&pn=$page" to "archives")
            add("https://api.bilibili.com/x/web-interface/newlist?rid=$rid&type=0&pn=$page&ps=20" to "archives")
        }
        var lastErr: Throwable? = null
        for ((url, arrayKey) in candidates) {
            try {
                val items = core.httpClient.get(url).use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("分区请求失败 HTTP ${resp.code}")
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val code = root.optInt("code", -1)
                    if (code != 0) return@use emptyList()
                    val dataObj = root.optJSONObject("data")
                    val arr = dataObj?.optJSONArray(arrayKey)
                        ?: dataObj?.optJSONArray("list")
                        ?: dataObj?.optJSONArray("archives")
                    parseVideoListArray(arr)
                }
                if (items.isNotEmpty()) return@withContext items
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                lastErr = t
            }
        }
        if (lastErr != null) throw lastErr
        emptyList()
    }

    suspend fun fetchDynamicPortalUps(): List<Pair<Long, String>> = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/polymer/web-dynamic/v1/portal"
        runCatching {
            core.httpClient.get(url).use { resp ->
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
                out
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun fetchDynamicVideos(
        offset: String = "",
        hostMid: Long = 0L,
        filterType: String = "video"
    ): DynamicFeedResult =
        withContext(Dispatchers.IO) {
            val offsetParam = if (offset.isNotBlank()) "&offset=$offset" else ""
            val hostParam = if (hostMid > 0L) "&host_mid=$hostMid" else ""
            val apiType = if (filterType == "video") "video" else "all"
            val url = "https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/all?type=$apiType&features=itemOpusStyle$hostParam$offsetParam"
            core.httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                core.inspectRiskCode(root)
                if (root.optInt("code", -1) != 0) {
                    throw AuthExpiredException("登录已失效或未登录，请扫码查看关注动态")
                }
                val data = root.optJSONObject("data") ?: return@withContext DynamicFeedResult(emptyList(), "")
                val nextOffset = data.optString("offset")
                val arr = data.optJSONArray("items") ?: return@withContext DynamicFeedResult(emptyList(), nextOffset)
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val dynId = item.optString("id_str").trim()
                    val modules = item.optJSONObject("modules") ?: continue
                    val authorObj = modules.optJSONObject("module_author")
                    val author = authorObj?.optString("name").orEmpty()
                    val authorMid = authorObj?.optLong("mid", 0L) ?: 0L
                    val authorFace = core.normalizeUrl(authorObj?.optString("face").orEmpty())
                    val pubTime = authorObj?.optString("pub_time").orEmpty()
                    val dyn = modules.optJSONObject("module_dynamic")
                    val origModules = item.optJSONObject("orig")?.optJSONObject("modules")
                    val origDyn = origModules?.optJSONObject("module_dynamic")
                    val major = dyn?.optJSONObject("major") ?: origDyn?.optJSONObject("major")
                    val archive = major?.optJSONObject("archive") ?: major?.optJSONObject("ugc_season")
                    val pgc = major?.optJSONObject("pgc")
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
                                viewCount = core.parseChineseCount(archive.optJSONObject("stat")?.optString("play").orEmpty()),
                                upMid = authorMid,
                                avatarUrl = authorFace
                            )
                        )
                    } else if (pgc != null && (pgc.optString("epid").isNotBlank() || pgc.optString("jump_url").isNotBlank())) {
                        val pgcTitle = core.unescapeHtml(pgc.optString("title"))
                        if (pgcTitle.isNotBlank()) {
                            out.add(
                                VideoItem(
                                    bvid = "opus_$dynId",
                                    aid = pgc.optLong("epid", 0L),
                                    cid = 0L,
                                    title = pgcTitle,
                                    coverUrl = core.normalizeUrl(pgc.optString("cover")),
                                    author = author.ifBlank { "番剧更新" },
                                    durationSec = 0,
                                    viewCount = 0L,
                                    upMid = authorMid,
                                    avatarUrl = authorFace,
                                    recommendReason = if (pubTime.isNotBlank()) "番剧 · $pubTime" else "番剧更新"
                                )
                            )
                        }
                    } else if (dynId.isNotBlank()) {
                        val opus = major?.optJSONObject("opus")
                        val articleMajor = major?.optJSONObject("article")
                        val liveRcmdJson = major?.optJSONObject("live_rcmd")?.optString("content").orEmpty()
                        val livePlayInfo = runCatching {
                            if (liveRcmdJson.isNotBlank()) JSONObject(liveRcmdJson).optJSONObject("live_play_info") else null
                        }.getOrNull()
                        val liveTitle = livePlayInfo?.optString("title").orEmpty()
                        val liveCover = core.normalizeUrl(livePlayInfo?.optString("cover").orEmpty())
                        val opusTitle = opus?.optString("title").orEmpty()
                        val articleTitle = articleMajor?.optString("title").orEmpty()
                        val summary = opus?.optJSONObject("summary")?.optString("text").orEmpty()
                        val desc = dyn?.optJSONObject("desc")?.optString("text").orEmpty()
                            .ifBlank { origDyn?.optJSONObject("desc")?.optString("text").orEmpty() }
                        val displayTitle = listOf(liveTitle, opusTitle, articleTitle, summary, desc)
                            .firstOrNull { it.isNotBlank() }
                            ?.replace("\n", " ")?.trim()?.take(48) ?: "$author 的动态"
                        val opusPics = opus?.optJSONArray("pics")
                        val drawItems = major?.optJSONObject("draw")?.optJSONArray("items")
                        val artCovers = articleMajor?.optJSONArray("covers")
                        val cover = when {
                            liveCover.isNotBlank() -> liveCover
                            opusPics != null && opusPics.length() > 0 -> core.normalizeUrl(opusPics.optJSONObject(0)?.optString("url").orEmpty())
                            drawItems != null && drawItems.length() > 0 -> core.normalizeUrl(drawItems.optJSONObject(0)?.optString("src").orEmpty())
                            artCovers != null && artCovers.length() > 0 -> core.normalizeUrl(artCovers.optString(0))
                            else -> authorFace
                        }
                        val cvId = articleMajor?.optLong("id") ?: 0L
                        val itemId = if (cvId > 0L) "cv$cvId" else "opus_$dynId"
                        val tag = when {
                            livePlayInfo != null -> "直播动态"
                            cvId > 0L -> "专栏"
                            origDyn != null -> "转发动态"
                            pubTime.isNotBlank() -> "图文 · $pubTime"
                            else -> "图文动态"
                        }
                        out.add(
                            VideoItem(
                                bvid = itemId,
                                aid = cvId,
                                cid = 0L,
                                title = displayTitle,
                                coverUrl = cover,
                                author = author.ifBlank { "动态" },
                                durationSec = 0,
                                viewCount = 0L,
                                upMid = authorMid,
                                avatarUrl = authorFace,
                                recommendReason = tag
                            )
                        )
                    }
                }
                val filtered = when (filterType) {
                    "video" -> out.filter { !it.bvid.startsWith("opus_") && !it.bvid.startsWith("cv", ignoreCase = true) }
                    "opus" -> out.filter { it.bvid.startsWith("opus_") || it.bvid.startsWith("cv", ignoreCase = true) }
                    else -> out
                }
                if (filtered.size < 12 && nextOffset.isNotBlank() && offset.isBlank()) {
                    val acc = filtered.toMutableList()
                    var curOff = nextOffset
                    repeat(2) {
                        if (acc.size >= 16 || curOff.isBlank()) return@repeat
                        val more = runCatching {
                            fetchDynamicVideos(offset = curOff, hostMid = hostMid, filterType = filterType)
                        }.onFailure { err ->
                            if (err is kotlinx.coroutines.CancellationException) throw err
                        }.getOrNull() ?: return@repeat
                        acc.addAll(more.items)
                        curOff = more.nextOffset
                    }
                    return@withContext DynamicFeedResult(acc.distinctBy { it.bvid }, curOff)
                }
                DynamicFeedResult(filtered, nextOffset)
            }
        }

    suspend fun fetchHistory(maxId: Long = 0L, viewAt: Long = 0L): HistoryFeedResult =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/web-interface/history/cursor?max=$maxId&view_at=$viewAt&type=archive&ps=20"
            core.httpClient.get(url).use { resp ->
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
                            coverUrl = core.normalizeUrl(obj.optString("cover")),
                            author = obj.optString("author_name"),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = 0L,
                            progressSec = obj.optInt("progress", 0).let { if (it < 0) -1 else it },
                            upMid = obj.optLong("author_mid", 0L),
                            avatarUrl = core.normalizeUrl(obj.optString("author_face"))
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

    suspend fun deleteHistoryItem(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/delete",
                mapOf("kid" to "archive_$aid", "csrf" to core.authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun fetchToView(): List<VideoItem> = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/x/v2/history/toview"
        core.httpClient.get(url).use { resp ->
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
                        coverUrl = core.normalizeUrl(obj.optString("pic")),
                        author = obj.optJSONObject("owner")?.optString("name").orEmpty(),
                        durationSec = obj.optInt("duration", 0),
                        viewCount = obj.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                        progressSec = obj.optInt("progress", 0).coerceAtLeast(0),
                        upMid = obj.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                        avatarUrl = core.normalizeUrl(obj.optJSONObject("owner")?.optString("face").orEmpty())
                    )
                )
            }
            out
        }
    }

    @Volatile private var cachedToViewAids: Set<Long> = emptySet()
    @Volatile private var cachedToViewAtMs: Long = 0L

    suspend fun isInToView(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn() || aid <= 0L) return@withContext false
        val now = System.currentTimeMillis()
        if (now - cachedToViewAtMs > 30_000L) {
            runCatching {
                val items = fetchToView()
                cachedToViewAids = items.map { it.aid }.toSet()
                cachedToViewAtMs = System.currentTimeMillis()
            }.onFailure { if (it is CancellationException) throw it }
        }
        aid in cachedToViewAids
    }

    suspend fun addToView(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        val ok = runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/toview/add",
                mapOf("aid" to aid.toString(), "csrf" to core.authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        if (ok) {
            cachedToViewAids = cachedToViewAids + aid
            cachedToViewAtMs = System.currentTimeMillis()
        }
        ok
    }

    suspend fun removeFromToView(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank() || aid <= 0L) return@withContext false
        val ok = runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/v2/history/toview/del",
                mapOf("aid" to aid.toString(), "csrf" to core.authStorage.biliJct)
            ).use { resp -> JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0 }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        if (ok) {
            cachedToViewAids = cachedToViewAids - aid
            cachedToViewAtMs = System.currentTimeMillis()
        }
        ok
    }

    suspend fun fetchFavFolders(rid: Long = 0L): List<FavFolder> = withContext(Dispatchers.IO) {
        val uid = core.authStorage.dedeUserId
        if (uid.isBlank()) throw AuthExpiredException("请先扫码登录以查看收藏夹")
        val suffix = if (rid > 0L) "&rid=$rid&type=2" else ""
        val url = "https://api.bilibili.com/x/v3/fav/folder/created/list-all?up_mid=$uid$suffix"
        core.httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
            val out = mutableListOf<FavFolder>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.add(
                    FavFolder(
                        id = obj.optLong("id", 0L),
                        title = obj.optString("title"),
                        mediaCount = obj.optInt("media_count", 0),
                        containsVideo = obj.optInt("fav_state", 0) == 1
                    )
                )
            }
            out
        }
    }

    suspend fun fetchCollectedFavFolders(): List<FavFolder> = withContext(Dispatchers.IO) {
        val uid = core.authStorage.dedeUserId
        if (uid.isBlank()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/v3/fav/folder/collected/list?pn=1&ps=20&up_mid=$uid&platform=web"
        runCatching {
            core.httpClient.get(url).use { resp ->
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun removeVideoFromFavFolder(aid: Long, folderId: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (core.authStorage.biliJct.isBlank() || aid <= 0L || folderId <= 0L) return@withContext false
            runCatching {
                core.httpClient.postForm(
                    "https://api.bilibili.com/x/v3/fav/resource/deal",
                    mapOf(
                        "rid" to aid.toString(),
                        "type" to "2",
                        "del_media_ids" to folderId.toString(),
                        "csrf" to core.authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        }

    suspend fun addVideoToFavFolder(aid: Long, folderId: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (core.authStorage.biliJct.isBlank()) return@withContext false
            runCatching {
                core.httpClient.postForm(
                    "https://api.bilibili.com/x/v3/fav/resource/deal",
                    mapOf(
                        "rid" to aid.toString(),
                        "type" to "2",
                        "add_media_ids" to folderId.toString(),
                        "csrf" to core.authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        }

    suspend fun fetchFavSeasonVideos(seasonId: Long, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/space/fav/season/list?season_id=$seasonId&pn=$page&ps=20"
            core.httpClient.get(url).use { resp ->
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
                            coverUrl = core.normalizeUrl(obj.optString("cover")),
                            author = upper?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("cnt_info")?.optLong("play", 0L) ?: 0L,
                            upMid = upper?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = core.normalizeUrl(upper?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchFavVideos(mediaId: Long, page: Int = 1): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val url = "https://api.bilibili.com/x/v3/fav/resource/list?media_id=$mediaId&pn=$page&ps=20"
            core.httpClient.get(url).use { resp ->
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
                            coverUrl = core.normalizeUrl(obj.optString("cover")),
                            author = obj.optJSONObject("upper")?.optString("name").orEmpty(),
                            durationSec = obj.optInt("duration", 0),
                            viewCount = obj.optJSONObject("cnt_info")?.optLong("play", 0L) ?: 0L,
                            upMid = obj.optJSONObject("upper")?.optLong("mid", 0L) ?: 0L,
                            avatarUrl = core.normalizeUrl(obj.optJSONObject("upper")?.optString("face").orEmpty())
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchFollowBangumi(page: Int = 1, followType: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val uid = core.authStorage.dedeUserId
        if (uid.isBlank()) throw AuthExpiredException("请先扫码登录以查看追番/追剧列表")
        val url = "https://api.bilibili.com/x/space/bangumi/follow/list?type=$followType&vmid=$uid&pn=$page&ps=20"
        core.httpClient.get(url).use { resp ->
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
                        coverUrl = core.normalizeUrl(obj.optString("cover")),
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

    suspend fun fetchPgcIndex(seasonType: Int, page: Int = 1): List<VideoItem> = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/pgc/season/index/result" +
            "?season_type=$seasonType&st=$seasonType&order=2&sort=0&page=$page&pagesize=20&type=1"
        core.httpClient.get(url).use { resp ->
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
                        coverUrl = core.normalizeUrl(obj.optString("cover")),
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
            core.httpClient.get(url).use { resp ->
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
                            title = title,
                            coverUrl = core.normalizeUrl(ep.optString("cover"))
                        )
                    )
                }
                out
            }
        }

    suspend fun fetchFollowings(page: Int = 1, pageSize: Int = 50): List<VideoItem> = withContext(Dispatchers.IO) {
        val uid = core.authStorage.dedeUserId.toLongOrNull() ?: return@withContext emptyList()
        val url = "https://api.bilibili.com/x/relation/followings" +
            "?vmid=$uid&pn=$page&ps=$pageSize&order=desc&order_type=attention"
        core.httpClient.get(url).use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("关注列表加载失败 HTTP ${resp.code}")
            val arr = JSONObject(resp.body?.string().orEmpty())
                .optJSONObject("data")
                ?.optJSONArray("list") ?: return@use emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val mid = obj.optLong("mid", 0L)
                if (mid <= 0L) continue
                val face = core.normalizeUrl(obj.optString("face"))
                val badge = if (obj.optInt("special", 0) == 1) "特别关注" else "已关注"
                out.add(
                    VideoItem(
                        bvid = "up_$mid",
                        aid = 0L,
                        cid = 0L,
                        title = obj.optString("uname"),
                        coverUrl = face,
                        author = obj.optString("sign").ifBlank { "暂无简介" },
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

    suspend fun fetchHotSearchWords(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = try {
                "https://api.bilibili.com/x/web-interface/wbi/search/square?${core.wbiSigner.signParams(mapOf("limit" to "10"))}"
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                "https://s.search.bilibili.com/main/hotword"
            }
            core.httpClient.get(url).use { resp ->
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun fetchSearchSuggest(term: String): List<String> = withContext(Dispatchers.IO) {
        if (term.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(term, "UTF-8")
        val url = "https://s.search.bilibili.com/main/suggest?term=$encoded&main_ver=v1"
        runCatching {
            core.httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val root = JSONObject(resp.body?.string().orEmpty())
                val tagArr = root.optJSONObject("result")?.optJSONArray("tag") ?: return@use emptyList()
                (0 until tagArr.length()).mapNotNull { idx ->
                    tagArr.optJSONObject(idx)?.optString("value")?.takeIf(String::isNotBlank)
                }.take(8)
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun searchVideos(keyword: String, page: Int = 1, order: String = "totalrank"): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val params = linkedMapOf(
                "search_type" to "video",
                "keyword" to keyword,
                "page" to page.toString(),
                "order" to order
            )
            val url = try {
                "https://api.bilibili.com/x/web-interface/wbi/search/type?${core.wbiSigner.signParams(params)}"
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                val enc = URLEncoder.encode(keyword, "UTF-8")
                "https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$enc&page=$page&order=$order"
            }

            core.httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                core.inspectRiskCode(root)
                val arr = root.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val bvid = obj.optString("bvid")
                    if (bvid.isBlank()) continue
                    val cleanTitle = core.unescapeHtml(obj.optString("title").replace(Regex("<[^>]+>"), ""))
                    out.add(
                        VideoItem(
                            bvid = bvid,
                            aid = obj.optLong("aid", 0L),
                            cid = 0L,
                            title = cleanTitle,
                            coverUrl = core.normalizeUrl(obj.optString("pic")),
                            author = obj.optString("author"),
                            durationSec = core.parseDurationText(obj.optString("duration")),
                            viewCount = obj.optLong("play", 0L),
                            upMid = obj.optLong("mid", 0L),
                            avatarUrl = core.normalizeUrl(obj.optString("upic")),
                            pubDateSec = obj.optLong("pubdate", 0L)
                        )
                    )
                }
                out
            }
        }

    suspend fun searchByType(
        keyword: String,
        searchType: String,
        page: Int = 1,
        order: String = "totalrank"
    ): List<VideoItem> =
        withContext(Dispatchers.IO) {
            if (searchType == "video") return@withContext searchVideos(keyword, page, order)
            val paramMap = linkedMapOf(
                "search_type" to searchType,
                "keyword" to keyword,
                "page" to page.toString()
            )
            if (searchType == "article" && order.isNotBlank()) {
                paramMap["order"] = order
            }
            val query = core.wbiSigner.signParams(paramMap)
            val url = "https://api.bilibili.com/x/web-interface/wbi/search/type?$query"
            core.httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("搜索失败 HTTP ${resp.code}")
                val root = JSONObject(resp.body?.string().orEmpty())
                core.inspectRiskCode(root)
                val data = root.optJSONObject("data")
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
                            val title = core.unescapeHtml(o.optString("title").replace(Regex("<.*?>"), ""))
                            list.add(
                                VideoItem(
                                    bvid = "ss$sid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = title,
                                    coverUrl = core.normalizeUrl(o.optString("cover")),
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
                            val uname = core.unescapeHtml(o.optString("uname"))
                            list.add(
                                VideoItem(
                                    bvid = "up_$mid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = uname,
                                    coverUrl = core.normalizeUrl(o.optString("upic")),
                                    author = "UP 主 · 粉丝 ${o.optLong("fans")}",
                                    durationSec = 0,
                                    viewCount = o.optLong("fans"),
                                    upMid = mid,
                                    avatarUrl = core.normalizeUrl(o.optString("upic"))
                                )
                            )
                        }
                        "live_room" -> {
                            val rid = o.optLong("roomid")
                            if (rid <= 0L) continue
                            val title = core.unescapeHtml(o.optString("title").replace(Regex("<.*?>"), ""))
                            list.add(
                                VideoItem(
                                    bvid = "live_$rid",
                                    aid = 0L,
                                    cid = 0L,
                                    title = title,
                                    coverUrl = core.normalizeUrl(o.optString("user_cover").ifBlank { o.optString("cover") }),
                                    author = o.optString("uname"),
                                    durationSec = 0,
                                    viewCount = o.optLong("online"),
                                    roomId = rid,
                                    upMid = o.optLong("uid"),
                                    avatarUrl = core.normalizeUrl(o.optString("uface"))
                                )
                            )
                        }
                        "article" -> {
                            val cvId = o.optLong("id")
                            if (cvId <= 0L) continue
                            val title = core.unescapeHtml(o.optString("title").replace(Regex("<.*?>"), ""))
                            val imgs = o.optJSONArray("image_urls")
                            val cover = if (imgs != null && imgs.length() > 0) core.normalizeUrl(imgs.optString(0)) else ""
                            val authorName = o.optString("category_name").ifBlank { "专栏" }
                            list.add(
                                VideoItem(
                                    bvid = "cv$cvId",
                                    aid = cvId,
                                    cid = 0L,
                                    title = title,
                                    coverUrl = cover,
                                    author = authorName,
                                    durationSec = 0,
                                    viewCount = o.optLong("view"),
                                    upMid = o.optLong("mid"),
                                    recommendReason = "专栏"
                                )
                            )
                        }
                    }
                }
                list
            }
        }
}
