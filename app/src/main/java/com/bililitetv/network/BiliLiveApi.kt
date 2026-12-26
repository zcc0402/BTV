package com.bililitetv.network

import com.bililitetv.data.AuthStorage
import com.bililitetv.util.CodecHelper
import com.bililitetv.model.AuthExpiredException
import com.bililitetv.model.BangumiEpisode
import com.bililitetv.model.LiveAreaTab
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
 * Live room discovery, play info, offline detection, and live danmaku info APIs.
 */
class BiliLiveApi(private val core: BiliApiCore) {

    companion object {
        val DEFAULT_AREA_TABS: List<LiveAreaTab> = listOf(
            LiveAreaTab(parentAreaId = 0, name = "热门直播", followedOnly = false, sortType = "online"),
            LiveAreaTab(parentAreaId = -1, name = "关注直播", followedOnly = true, sortType = "online"),
            LiveAreaTab(parentAreaId = 0, name = "全部直播", followedOnly = false, sortType = "live_time"),
            LiveAreaTab(parentAreaId = 2, name = "网游"),
            LiveAreaTab(parentAreaId = 3, name = "手游"),
            LiveAreaTab(parentAreaId = 6, name = "单机游戏"),
            LiveAreaTab(parentAreaId = 1, name = "娱乐"),
            LiveAreaTab(parentAreaId = 9, name = "虚拟主播"),
            LiveAreaTab(parentAreaId = 5, name = "电台"),
            LiveAreaTab(parentAreaId = 10, name = "生活"),
            LiveAreaTab(parentAreaId = 11, name = "知识"),
            LiveAreaTab(parentAreaId = 13, name = "赛事")
        )
    }

    suspend fun fetchLiveAreaTabs(): List<LiveAreaTab> = withContext(Dispatchers.IO) {
        val base = listOf(
            LiveAreaTab(parentAreaId = 0, name = "热门直播", followedOnly = false, sortType = "online"),
            LiveAreaTab(parentAreaId = -1, name = "关注直播", followedOnly = true, sortType = "online"),
            LiveAreaTab(parentAreaId = 0, name = "全部直播", followedOnly = false, sortType = "live_time")
        )
        runCatching {
            val url = "https://api.live.bilibili.com/xlive/web-interface/v1/index/getWebAreaList?source_id=2"
            core.httpClient.get(url).use { resp ->
                val root = JSONObject(resp.body?.string().orEmpty())
                val arr = root.optJSONObject("data")?.optJSONArray("data") ?: return@use DEFAULT_AREA_TABS
                val dynamicAreas = mutableListOf<LiveAreaTab>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optInt("id", 0)
                    val name = obj.optString("name").trim()
                    if (id > 0 && name.isNotBlank() && dynamicAreas.none { it.parentAreaId == id }) {
                        dynamicAreas.add(LiveAreaTab(parentAreaId = id, name = name))
                    }
                }
                if (dynamicAreas.isNotEmpty()) base + dynamicAreas else DEFAULT_AREA_TABS
            }
        }.getOrDefault(DEFAULT_AREA_TABS)
    }

    suspend fun fetchLiveRooms(
        followedOnly: Boolean,
        page: Int = 1,
        parentAreaId: Int = 0,
        sortType: String = "online"
    ): List<VideoItem> =
        withContext(Dispatchers.IO) {
            if (followedOnly) {
                val url = "https://api.live.bilibili.com/xlive/web-ucenter/user/following?page=$page&page_size=20"
                return@withContext parseLiveListUrl(url, followedOnly = true)
            }
            val safeAreaId = parentAreaId.coerceAtLeast(0)
            val safeSort = sortType.ifBlank { "online" }
            val signedQuery = runCatching {
                core.wbiSigner.signParams(
                    mapOf(
                        "platform" to "web",
                        "parent_area_id" to safeAreaId.toString(),
                        "area_id" to "0",
                        "sort_type" to safeSort,
                        "page" to page.toString()
                    )
                )
            }.getOrNull()
            val candidates = buildList<String> {
                if (!signedQuery.isNullOrBlank()) {
                    add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?$signedQuery")
                }
                add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?platform=web&parent_area_id=$safeAreaId&area_id=0&sort_type=$safeSort&page=$page")
                if (safeAreaId == 0) {
                    add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getUserRecommend?platform=web&page_size=20&page=$page")
                    add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?platform=web&parent_area_id=2&area_id=0&sort_type=online&page=$page")
                    add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?platform=web&parent_area_id=1&area_id=0&sort_type=online&page=$page")
                } else {
                    add("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?platform=web&parent_area_id=$safeAreaId&area_id=0&page=$page")
                }
            }
            for (u in candidates) {
                val list = runCatching { parseLiveListUrl(u, followedOnly = false) }.getOrDefault(emptyList())
                if (list.isNotEmpty()) return@withContext list
            }
            emptyList()
        }

    private fun parseLiveListUrl(url: String, followedOnly: Boolean): List<VideoItem> {
        core.httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            val data = root.optJSONObject("data") ?: return emptyList()
            val arr = data.optJSONArray("list") ?: return emptyList()
            val out = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (followedOnly && obj.optInt("live_status", 1) != 1) continue
                val roomId = obj.optLong("roomid", 0L).takeIf { it > 0L }
                    ?: obj.optLong("room_id", 0L)
                if (roomId <= 0L) continue
                val cover = obj.optString("cover")
                    .ifBlank { obj.optString("user_cover") }
                    .ifBlank { obj.optString("system_cover") }
                    .ifBlank { obj.optString("face") }
                out.add(
                    VideoItem(
                        bvid = "LIVE_$roomId",
                        aid = 0L,
                        cid = 0L,
                        title = "[直播] ${obj.optString("title")}",
                        coverUrl = core.normalizeUrl(cover),
                        author = obj.optString("uname"),
                        durationSec = 0,
                        viewCount = obj.optLong("online", 0L),
                        roomId = roomId,
                        upMid = obj.optLong("uid", 0L),
                        avatarUrl = core.normalizeUrl(obj.optString("face"))
                    )
                )
            }
            return out
        }
    }

    suspend fun fetchLiveHlsUrl(roomId: Long): String = withContext(Dispatchers.IO) {
        val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
            "?room_id=$roomId&protocol=0,1&format=0,1,2&codec=0,1&qn=10000&platform=web"
        core.httpClient.get(url).use { resp ->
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

    suspend fun fetchLiveDanmuInfo(roomId: Long): LiveDanmuInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val query = core.wbiSigner.signParams(mapOf("id" to roomId.toString(), "type" to "0"))
            val url = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$query"
            core.httpClient.get(url).use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                val token = data.optString("token")
                val hostObj = data.optJSONArray("host_list")?.optJSONObject(0)
                val host = hostObj?.optString("host").orEmpty().ifBlank { "broadcastlv.chat.bilibili.com" }
                val wssPort = hostObj?.optInt("wss_port", 443) ?: 443
                LiveDanmuInfo(wsUrl = "wss://$host:$wssPort/sub", token = token)
            }
        }.getOrNull()
    }

    suspend fun fetchLiveStreamInfo(roomId: Long, targetQn: Int = 10000): LiveStreamInfo =
        withContext(Dispatchers.IO) {
            val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
                "?room_id=$roomId&no_playurl=0&mask=1&qn=$targetQn&platform=web&protocol=0,1&format=0,1,2&codec=0,1,2"
            var resolvedUrl = ""
            var actualQn = targetQn
            var uid = 0L
            var liveStatus = -1
            val qns = linkedSetOf<Int>()
            val collectedLines = linkedSetOf<String>()

            core.httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("直播流获取失败 HTTP ${resp.code}")
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?: throw IllegalStateException("直播间数据为空")
                uid = data.optLong("uid")
                liveStatus = data.optInt("live_status", -1)
                val playurl = data.optJSONObject("playurl_info")?.optJSONObject("playurl")
                val qnDesc = playurl?.optJSONArray("g_qn_desc")
                if (qnDesc != null) {
                    for (i in 0 until qnDesc.length()) {
                        val q = qnDesc.optJSONObject(i)?.optInt("qn") ?: 0
                        if (q > 0) qns.add(q)
                    }
                }
                val allUrls = linkedSetOf<String>()
                val streams = playurl?.optJSONArray("stream")
                if (streams != null) {
                    for (i in 0 until streams.length()) {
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
                                    if (resolvedUrl.isBlank()) {
                                        actualQn = c.optInt("current_qn", targetQn)
                                    }
                                    for (uIdx in 0 until infos.length()) {
                                        val ui = infos.optJSONObject(uIdx) ?: continue
                                        val full = "${ui.optString("host")}$baseUrl${ui.optString("extra")}"
                                        if (full.startsWith("http") && allUrls.size < 6) {
                                            allUrls.add(full)
                                            if (resolvedUrl.isBlank()) resolvedUrl = full
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (resolvedUrl.isBlank()) {
                    val fallback = fetchLiveHlsUrl(roomId)
                    if (fallback.isNotBlank()) {
                        resolvedUrl = fallback
                        allUrls.add(fallback)
                    }
                }
                // Store collected lines in outer scope
                collectedLines.addAll(allUrls)
            }

            var title = ""
            var uname = ""
            runCatching {
                core.httpClient.get("https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom?room_id=$roomId").use { r ->
                    if (r.isSuccessful) {
                        val d = JSONObject(r.body?.string().orEmpty()).optJSONObject("data")
                        val ri = d?.optJSONObject("room_info")
                        val ai = d?.optJSONObject("anchor_info")?.optJSONObject("base_info")
                        if (uid <= 0L) uid = ri?.optLong("uid") ?: 0L
                        if (liveStatus < 0) liveStatus = ri?.optInt("live_status", -1) ?: -1
                        title = ri?.optString("title").orEmpty()
                        uname = ai?.optString("uname").orEmpty()
                    }
                }
            }
            val finalUrls = collectedLines.toList().ifEmpty { listOfNotNull(resolvedUrl.takeIf { it.isNotBlank() }) }
            val resolvedLiveStatus = if (liveStatus >= 0) liveStatus else if (finalUrls.isNotEmpty()) 1 else 0

            LiveStreamInfo(
                url = resolvedUrl,
                currentQn = actualQn,
                availableQns = qns.sortedDescending(),
                uid = uid,
                uname = uname,
                title = title,
                urls = finalUrls,
                liveStatus = resolvedLiveStatus
            )
        }

    suspend fun fetchUpLiveStatus(mid: Long): UpLiveStatus = withContext(Dispatchers.IO) {
        if (mid <= 0L) return@withContext UpLiveStatus(false)
        runCatching {
            val url = "https://api.live.bilibili.com/room/v1/Room/getRoomInfoOld?mid=$mid"
            core.httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use UpLiveStatus(false)
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")
                    ?: return@use UpLiveStatus(false)
                val liveStatus = data.optInt("liveStatus", 0)
                val roomId = data.optLong("roomid", 0L)
                UpLiveStatus(
                    isLive = liveStatus == 1 && roomId > 0L,
                    roomId = roomId,
                    title = data.optString("title").orEmpty(),
                    coverUrl = core.normalizeUrl(data.optString("cover"))
                )
            }
        }.getOrDefault(UpLiveStatus(false))
    }
}
