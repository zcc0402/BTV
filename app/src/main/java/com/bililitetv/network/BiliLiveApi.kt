package com.bililitetv.network

import com.bililitetv.model.LiveAreaTab
import com.bililitetv.model.LiveDanmuInfo
import com.bililitetv.model.LiveStreamInfo
import com.bililitetv.model.UpLiveStatus
import com.bililitetv.model.VideoItem
import com.bililitetv.util.CrashLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Live room discovery, play info, offline detection, and live danmaku info APIs.
 */
class BiliLiveApi(private val core: BiliApiCore) {

    companion object {
        val DEFAULT_AREA_TABS: List<LiveAreaTab> = listOf(
            LiveAreaTab(parentAreaId = 0, name = "热门直播", followedOnly = false, sortType = "online"),
            LiveAreaTab(parentAreaId = -1, name = "关注直播", followedOnly = true, sortType = "online"),
            LiveAreaTab(parentAreaId = 0, name = "全部直播", followedOnly = false, sortType = "livetime"),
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

        private val LIVE_PCDN_REGEX = Regex("""//xy\d+x\d+""", RegexOption.IGNORE_CASE)

        fun isLivePcdnUrl(url: String): Boolean {
            return url.contains(".mcdn.bilivideo.cn", ignoreCase = true) ||
                url.contains(".szbdyd.com", ignoreCase = true) ||
                url.contains("mcdn.bilivideo", ignoreCase = true) ||
                url.contains("pcdn", ignoreCase = true) ||
                LIVE_PCDN_REGEX.containsMatchIn(url)
        }

        /**
         * Prioritize official CDN nodes over PCDN nodes and interleave HLS/FLV protocols
         * so automatic stall failover immediately gets cross-protocol diversity.
         */
        fun rankLiveStreamUrls(rawUrls: List<String>, maxCount: Int = 8): List<String> {
            val dedup = rawUrls.asSequence()
                .map { it.trim() }
                .filter { it.startsWith("http") }
                .distinct()
                .toList()
            if (dedup.isEmpty()) return emptyList()

            val officialHls = ArrayList<String>(dedup.size)
            val officialOther = ArrayList<String>(dedup.size)
            val pcdn = ArrayList<String>()
            for (url in dedup) {
                if (isLivePcdnUrl(url)) {
                    pcdn.add(url)
                } else if (url.contains(".m3u8", ignoreCase = true)) {
                    officialHls.add(url)
                } else {
                    officialOther.add(url)
                }
            }

            val limit = maxCount.coerceAtLeast(1)
            val ranked = ArrayList<String>(minOf(dedup.size, limit))
            val maxOfficial = maxOf(officialHls.size, officialOther.size)
            for (i in 0 until maxOfficial) {
                if (i < officialHls.size && ranked.size < limit) ranked.add(officialHls[i])
                if (i < officialOther.size && ranked.size < limit) ranked.add(officialOther[i])
                if (ranked.size >= limit) break
            }
            if (ranked.size < limit) {
                for (url in pcdn) {
                    ranked.add(url)
                    if (ranked.size >= limit) break
                }
            }
            return ranked
        }

        fun pickLowerLiveQn(currentQn: Int, availableQns: List<Int>): Int? {
            val lower = availableQns.filter { it in 1 until currentQn }.maxOrNull()
            if (lower != null) return lower
            return if (currentQn > 10000) 10000 else null
        }

        internal fun roomMetaWaitTimeoutMs(hasPlayableUrls: Boolean, hasUid: Boolean): Long {
            return if (hasPlayableUrls && hasUid) 120L else 2_500L
        }
    }

    private val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightLiveStreams = ConcurrentHashMap<String, Deferred<LiveStreamInfo>>()

    suspend fun fetchLiveAreaTabs(): List<LiveAreaTab> = withContext(Dispatchers.IO) {
        val base = listOf(
            LiveAreaTab(parentAreaId = 0, name = "热门直播", followedOnly = false, sortType = "online"),
            LiveAreaTab(parentAreaId = -1, name = "关注直播", followedOnly = true, sortType = "online"),
            LiveAreaTab(parentAreaId = 0, name = "全部直播", followedOnly = false, sortType = "livetime")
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(DEFAULT_AREA_TABS)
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
            // Bilibili room/v3/Area/getRoomList uses "online" or "livetime" (without underscore)
            val normalizedSort = when (sortType.lowercase()) {
                "live_time", "livetime" -> "livetime"
                "online" -> "online"
                else -> "online"
            }

            // Tier 1: Classic room/v3/Area/getRoomList (no WBI required, supports parent_area_id=0 & all areas)
            val v3Candidates = buildList<String> {
                add(
                    "https://api.live.bilibili.com/room/v3/Area/getRoomList" +
                        "?platform=web&parent_area_id=$safeAreaId&cate_id=0&area_id=0" +
                        "&sort_type=$normalizedSort&page=$page&page_size=24"
                )
                if (normalizedSort == "livetime") {
                    add(
                        "https://api.live.bilibili.com/room/v3/Area/getRoomList" +
                            "?platform=web&parent_area_id=$safeAreaId&cate_id=0&area_id=0" +
                            "&sort_type=&page=$page&page_size=24"
                    )
                }
            }
            for (u in v3Candidates) {
                ensureActive()
                val list = runCatching { parseLiveListUrl(u, followedOnly = false) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())
                if (list.isNotEmpty()) return@withContext list
            }

            // Tier 2: WBI-signed second/getList with web_location=444.43
            ensureActive()
            val signedSecondQuery = runCatching {
                core.wbiSigner.signParams(
                    mapOf(
                        "platform" to "web",
                        "parent_area_id" to safeAreaId.toString(),
                        "area_id" to "0",
                        "sort_type" to normalizedSort,
                        "page" to page.toString(),
                        "web_location" to "444.43"
                    )
                )
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
            if (!signedSecondQuery.isNullOrBlank()) {
                ensureActive()
                val list = runCatching {
                    parseLiveListUrl(
                        "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?$signedSecondQuery",
                        followedOnly = false
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                if (list.isNotEmpty()) return@withContext list
            }

            // Tier 3 (for 热门直播 / 全部直播 parent_area_id == 0):
            // Try WBI-signed getUserRecommend + Live homepage index/getList + multi-area aggregation
            if (safeAreaId == 0) {
                ensureActive()
                val signedRecQuery = runCatching {
                    core.wbiSigner.signParams(
                        mapOf(
                            "platform" to "web",
                            "page_size" to "24",
                            "page" to page.toString(),
                            "web_location" to "444.43"
                        )
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                if (!signedRecQuery.isNullOrBlank()) {
                    ensureActive()
                    val recList = runCatching {
                        parseLiveListUrl(
                            "https://api.live.bilibili.com/xlive/web-interface/v1/second/getUserRecommend?$signedRecQuery",
                            followedOnly = false
                        )
                    }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                    if (recList.isNotEmpty()) return@withContext recList
                }

                if (page == 1) {
                    ensureActive()
                    val indexList = runCatching { fetchLiveIndexHotRooms() }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(emptyList())
                    if (indexList.isNotEmpty()) {
                        return@withContext if (normalizedSort == "online") {
                            indexList.sortedByDescending { it.viewCount }
                        } else {
                            indexList
                        }
                    }
                }

                // Final guaranteed fallback: concurrently aggregate top live partitions
                ensureActive()
                val aggregated = aggregatePopularAreas(page = page, sortByOnline = normalizedSort == "online")
                if (aggregated.isNotEmpty()) return@withContext aggregated
            } else {
                // Unsigned fallback for specific area
                ensureActive()
                val fallback = runCatching {
                    parseLiveListUrl(
                        "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList" +
                            "?platform=web&parent_area_id=$safeAreaId&area_id=0&page=$page",
                        followedOnly = false
                    )
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                if (fallback.isNotEmpty()) return@withContext fallback
            }

            emptyList()
        }

    private suspend fun aggregatePopularAreas(page: Int, sortByOnline: Boolean): List<VideoItem> = coroutineScope {
        val topAreaIds = listOf(2, 3, 6, 1, 9) // 网游, 手游, 单机, 娱乐, 虚拟主播
        val results = topAreaIds.map { areaId ->
            async(Dispatchers.IO) {
                val url = "https://api.live.bilibili.com/room/v3/Area/getRoomList" +
                    "?platform=web&parent_area_id=$areaId&cate_id=0&area_id=0" +
                    "&sort_type=${if (sortByOnline) "online" else "livetime"}&page=$page&page_size=8"
                runCatching { parseLiveListUrl(url, followedOnly = false) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(emptyList())
            }
        }.awaitAll()

        val seen = HashSet<Long>()
        val merged = mutableListOf<VideoItem>()
        if (sortByOnline) {
            results.flatten().sortedByDescending { it.viewCount }.forEach { item ->
                if (seen.add(item.roomId)) merged.add(item)
            }
        } else {
            // Interleave across partitions for variety in "全部直播"
            val maxLen = results.maxOfOrNull { it.size } ?: 0
            for (idx in 0 until maxLen) {
                for (bucket in results) {
                    val item = bucket.getOrNull(idx) ?: continue
                    if (seen.add(item.roomId)) merged.add(item)
                }
            }
        }
        merged.take(24)
    }

    private fun fetchLiveIndexHotRooms(): List<VideoItem> {
        val url = "https://api.live.bilibili.com/xlive/web-interface/v1/index/getList?platform=web"
        core.httpClient.get(url).use { resp ->
            val root = JSONObject(resp.body?.string().orEmpty())
            val data = root.optJSONObject("data") ?: return emptyList()
            val roomModules = data.optJSONArray("room_list") ?: return emptyList()
            val seen = HashSet<Long>()
            val out = mutableListOf<VideoItem>()
            for (m in 0 until roomModules.length()) {
                val mod = roomModules.optJSONObject(m) ?: continue
                val arr = mod.optJSONArray("list") ?: continue
                parseLiveRoomArray(arr, followedOnly = false).forEach { item ->
                    if (seen.add(item.roomId)) out.add(item)
                }
            }
            return out
        }
    }

    private fun parseLiveListUrl(url: String, followedOnly: Boolean): List<VideoItem> {
        core.httpClient.get(url).use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (bodyStr.isBlank()) return emptyList()
            val root = JSONObject(bodyStr)
            val code = root.optInt("code", 0)
            if (code != 0) {
                CrashLogger.logError("LIVE", "Live API code=$code msg=${root.optString("message")} url=${url.substringBefore("?")}")
                return emptyList()
            }
            val data = root.optJSONObject("data") ?: return emptyList()
            val arr = data.optJSONArray("list") ?: return emptyList()
            return parseLiveRoomArray(arr, followedOnly)
        }
    }

    private fun parseLiveRoomArray(arr: JSONArray, followedOnly: Boolean): List<VideoItem> {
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
                .ifBlank { obj.optString("keyframe") }
                .ifBlank { obj.optString("face") }
            val areaName = obj.optString("area_name")
                .ifBlank { obj.optString("area_v2_name") }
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
                    avatarUrl = core.normalizeUrl(obj.optString("face")),
                    recommendReason = areaName
                )
            )
        }
        return out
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
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    private data class RoomMetaSnippet(
        val uid: Long = 0L,
        val liveStatus: Int = -1,
        val title: String = "",
        val uname: String = ""
    )

    suspend fun fetchLiveStreamInfo(roomId: Long, targetQn: Int = 10000): LiveStreamInfo = run {
        val accountKey = core.authStorage.dedeUserId.ifBlank { "guest" }
        val key = "$accountKey:$roomId:$targetQn"
        BiliVideoApi.coalesceInFlight(liveScope, inFlightLiveStreams, key) {
            fetchLiveStreamInfoNetwork(roomId, targetQn)
        }
    }

    private suspend fun fetchLiveStreamInfoNetwork(roomId: Long, targetQn: Int): LiveStreamInfo =
        withContext(Dispatchers.IO) {
            coroutineScope {
                val roomMetaDef = async {
                    runCatching {
                        core.httpClient.get("https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByRoom?room_id=$roomId").use { r ->
                            if (!r.isSuccessful) return@use RoomMetaSnippet()
                            val d = JSONObject(r.body?.string().orEmpty()).optJSONObject("data")
                            val ri = d?.optJSONObject("room_info")
                            val ai = d?.optJSONObject("anchor_info")?.optJSONObject("base_info")
                            RoomMetaSnippet(
                                uid = ri?.optLong("uid") ?: 0L,
                                liveStatus = ri?.optInt("live_status", -1) ?: -1,
                                title = ri?.optString("title").orEmpty(),
                                uname = ai?.optString("uname").orEmpty()
                            )
                        }
                    }.onFailure { if (it is CancellationException) throw it }.getOrDefault(RoomMetaSnippet())
                }

                val url = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo" +
                    "?room_id=$roomId&no_playurl=0&mask=1&qn=$targetQn&platform=web&protocol=0,1&format=0,1,2&codec=0,1,2"
                var actualQn = targetQn
                var uid = 0L
                var liveStatus = -1
                val qns = linkedSetOf<Int>()
                val rawUrls = linkedSetOf<String>()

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
                    var foundActualQn = false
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
                                        if (!foundActualQn) {
                                            actualQn = c.optInt("current_qn", targetQn)
                                            foundActualQn = true
                                        }
                                        for (uIdx in 0 until infos.length()) {
                                            val ui = infos.optJSONObject(uIdx) ?: continue
                                            val full = "${ui.optString("host")}$baseUrl${ui.optString("extra")}"
                                            if (full.startsWith("http")) {
                                                rawUrls.add(full)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (rawUrls.isEmpty() && (liveStatus == 1 || liveStatus < 0)) {
                        ensureActive()
                        val fallback = runCatching { fetchLiveHlsUrl(roomId) }
                            .onFailure { if (it is CancellationException) throw it }
                            .getOrNull().orEmpty()
                        if (fallback.isNotBlank()) rawUrls.add(fallback)
                    }
                }

               val metaTimeoutMs = roomMetaWaitTimeoutMs(rawUrls.isNotEmpty(), uid > 0L)
                val meta = withTimeoutOrNull(metaTimeoutMs) { roomMetaDef.await() } ?: run {
                    roomMetaDef.cancel()
                    RoomMetaSnippet()
                }
                if (uid <= 0L) uid = meta.uid
                if (liveStatus < 0) liveStatus = meta.liveStatus
                val finalUrls = rankLiveStreamUrls(rawUrls.toList(), maxCount = 8)
                val resolvedUrl = finalUrls.firstOrNull().orEmpty()
                val resolvedLiveStatus = if (liveStatus >= 0) liveStatus else if (finalUrls.isNotEmpty()) 1 else 0

                LiveStreamInfo(
                    url = resolvedUrl,
                    currentQn = actualQn,
                    availableQns = qns.sortedDescending(),
                    uid = uid,
                    uname = meta.uname,
                    title = meta.title,
                    urls = finalUrls,
                    liveStatus = resolvedLiveStatus
                )
            }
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(UpLiveStatus(false))
    }
}
