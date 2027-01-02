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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.ConcurrentHashMap


/**
 * Video detail, 4K/HDR DASH stream resolution, danmaku, subtitles, videoshot, and interactions.
 */
class BiliVideoApi(private val core: BiliApiCore, private val social: BiliSocialApi) {

    private data class CachedDetail(val detail: VideoDetail, val cachedAtMs: Long)

    private val apiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val detailCacheLock = Any()
    private val detailCache = object : LinkedHashMap<String, CachedDetail>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDetail>?): Boolean = size > 32
    }
    private val inFlightDetails = ConcurrentHashMap<String, Deferred<VideoDetail>>()
    private val inFlightStreams = ConcurrentHashMap<String, Deferred<PlayStreamInfo>>()

    companion object {
        private val PCDN_XY_REGEX = Regex("""//xy\d+x\d+""")
        private val PCDN_IPV4_PORT_REGEX = Regex("""//\d{1,3}(?:\.\d{1,3}){3}:\d+""")

        internal const val DETAIL_CACHE_TTL_MS = 60_000L

        internal fun isDetailCacheFresh(cachedAtMs: Long, nowMs: Long, ttlMs: Long = DETAIL_CACHE_TTL_MS): Boolean {
            return cachedAtMs > 0L && nowMs >= cachedAtMs && (nowMs - cachedAtMs) <= ttlMs
        }

        internal suspend fun <K : Any, V> coalesceInFlight(
            scope: CoroutineScope,
            inFlight: ConcurrentHashMap<K, Deferred<V>>,
            key: K,
            block: suspend () -> V
        ): V {
            while (true) {
                val existing = inFlight[key]
                if (existing != null && !existing.isCompleted) {
                    return existing.await()
                }
                var createdRef: Deferred<V>? = null
                val created = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        block()
                    } finally {
                        val ref = createdRef
                        if (ref != null) inFlight.remove(key, ref)
                    }
                }
                createdRef = created
                val prev = if (existing == null) {
                    inFlight.putIfAbsent(key, created)
                } else {
                    if (inFlight.replace(key, existing, created)) null else inFlight[key]
                }
                if (prev == null) {
                    created.start()
                    return created.await()
                } else {
                    created.cancel()
                    if (!prev.isCompleted) return prev.await()
                }
            }
        }

        private fun isPcdnUrlLower(low: String): Boolean {
            return low.contains(".mcdn.bilivideo.cn") ||
                low.contains(".szbdyd.com") ||
                low.contains("mcdn.bilivideo") ||
                low.contains(".pcdn.") ||
                low.contains("upos-sz-estgoss") ||
                PCDN_XY_REGEX.containsMatchIn(low) ||
                PCDN_IPV4_PORT_REGEX.containsMatchIn(low)
        }

        internal fun isPcdnUrl(url: String): Boolean = isPcdnUrlLower(url.lowercase())

        private fun isOfficialDomesticMirrorLower(low: String): Boolean {
            return low.contains("upos-sz-mirror") && !low.contains("mirrorakam")
        }

        internal fun rankVodStreamUrls(urls: List<String>): List<String> {
            if (urls.size <= 1) return urls
            val tier0Mirror = mutableListOf<String>()
            val tier1Official = mutableListOf<String>()
            val tier2Pcdn = mutableListOf<String>()
            for (u in urls) {
                val low = u.lowercase()
                when {
                    isPcdnUrlLower(low) -> tier2Pcdn.add(u)
                    isOfficialDomesticMirrorLower(low) -> tier0Mirror.add(u)
                    else -> tier1Official.add(u)
                }
            }
            return tier0Mirror + tier1Official + tier2Pcdn
        }
    }

    suspend fun fetchVideoDetail(bvid: String): VideoDetail {
        val accountKey = core.authStorage.dedeUserId.ifBlank { "guest" }
        val key = "$accountKey:$bvid"
        synchronized(detailCacheLock) {
            val cached = detailCache[key]
            if (cached != null && isDetailCacheFresh(cached.cachedAtMs, System.currentTimeMillis())) {
                return cached.detail
            }
        }
        return coalesceInFlight(apiScope, inFlightDetails, key) {
            fetchVideoDetailNetwork(bvid)
        }
    }

    private suspend fun fetchVideoDetailNetwork(bvid: String): VideoDetail = withContext(Dispatchers.IO) {
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        val accountKey = core.authStorage.dedeUserId.ifBlank { "guest" }
        val key = "$accountKey:$bvid"
        val detail = core.httpClient.get(url).use { resp ->
            val root = core.parseBiliJson(resp.body?.string())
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
                coverUrl = core.normalizeUrl(data.optString("pic")),
                author = data.optJSONObject("owner")?.optString("name").orEmpty(),
                upMid = data.optJSONObject("owner")?.optLong("mid", 0L) ?: 0L,
                viewCount = stat?.optLong("view", 0L) ?: 0L,
                danmakuCount = stat?.optLong("danmaku", 0L) ?: 0L,
                likeCount = stat?.optLong("like", 0L) ?: 0L,
                pages = pages,
                seasonTitle = data.optJSONObject("ugc_season")?.optString("title").orEmpty(),
                seasonEpisodes = core.parseUgcSeasonEpisodes(data.optJSONObject("ugc_season")),
                pubDateSec = data.optLong("pubdate", 0L),
                upAvatarUrl = core.normalizeUrl(data.optJSONObject("owner")?.optString("face").orEmpty())
            )
        }
        synchronized(detailCacheLock) {
            detailCache[key] = CachedDetail(detail, System.currentTimeMillis())
        }
        detail
    }

    suspend fun fetchVideoTags(bvid: String): List<String> = withContext(Dispatchers.IO) {
        if (bvid.isBlank()) return@withContext emptyList()
        runCatching {
            val url = "https://api.bilibili.com/x/web-interface/view/detail/tag?bvid=$bvid"
            core.httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return@use emptyList()
                val out = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val name = arr.optJSONObject(i)?.optString("tag_name").orEmpty().trim()
                    if (name.isNotBlank()) out.add(name)
                    if (out.size >= 12) break
                }
                out.toList()
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun fetchRelatedVideos(bvid: String): List<VideoItem> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://api.bilibili.com/x/web-interface/archive/related?bvid=$bvid"
            core.httpClient.get(url).use { resp ->
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return@use emptyList()
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rbvid = obj.optString("bvid")
                    if (rbvid.isBlank()) continue
                    out.add(
                        VideoItem(
                            bvid = rbvid,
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }

    suspend fun likeVideo(aid: Long, like: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/archive/like",
                mapOf("aid" to aid.toString(), "like" to if (like) "1" else "2", "csrf" to core.authStorage.biliJct)
            ).use { resp ->
                val code = JSONObject(resp.body?.string().orEmpty()).optInt("code", -1)
                code == 0 || (like && code == 65006)
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun fetchVideoInteractState(aid: Long, upMid: Long): VideoInteractState = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn() || aid <= 0L) return@withContext VideoInteractState()
        coroutineScope {
            val likedDef = async {
                runCatching {
                    core.httpClient.get("https://api.bilibili.com/x/web-interface/archive/has/like?aid=$aid").use { r ->
                        JSONObject(r.body?.string().orEmpty()).optInt("data", 0) == 1
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
            }
            val coinsDef = async {
                runCatching {
                    core.httpClient.get("https://api.bilibili.com/x/web-interface/archive/coins?aid=$aid").use { r ->
                        JSONObject(r.body?.string().orEmpty()).optJSONObject("data")?.optInt("multiply", 0) ?: 0
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(0)
            }
            val favouredDef = async {
                runCatching {
                    core.httpClient.get("https://api.bilibili.com/x/v2/fav/video/favoured?aid=$aid").use { r ->
                        JSONObject(r.body?.string().orEmpty()).optJSONObject("data")?.optBoolean("favoured", false) == true
                    }
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
            }
            val followingDef = async {
                if (upMid > 0L) {
                    runCatching { social.checkFollowing(upMid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(false)
                } else false
            }
            VideoInteractState(
                liked = likedDef.await(),
                coins = coinsDef.await(),
                favoured = favouredDef.await(),
                followingUp = followingDef.await()
            )
        }
    }

    suspend fun coinVideo(aid: Long, multiply: Int = 1): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/coin/add",
                mapOf(
                    "aid" to aid.toString(),
                    "multiply" to multiply.toString(),
                    "select_like" to "1",
                    "csrf" to core.authStorage.biliJct
                )
            ).use { resp ->
                val code = JSONObject(resp.body?.string().orEmpty()).optInt("code", -1)
                code == 0 || code == 34005
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun tripleVideo(aid: Long): Boolean = withContext(Dispatchers.IO) {
        if (core.authStorage.biliJct.isBlank()) return@withContext false
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/web-interface/archive/like/triple",
                mapOf("aid" to aid.toString(), "csrf" to core.authStorage.biliJct)
            ).use { resp ->
                JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    }

    suspend fun reportHeartbeat(aid: Long, cid: Long, playedSec: Long) = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn() || aid <= 0L || cid <= 0L) return@withContext
        runCatching {
            core.httpClient.postForm(
                "https://api.bilibili.com/x/click-interface/web/heartbeat",
                mapOf(
                    "aid" to aid.toString(),
                    "cid" to cid.toString(),
                    "played_time" to playedSec.toString(),
                    "csrf" to core.authStorage.biliJct
                )
            ).close()
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun fetchPlayStream(
        bvid: String,
        cid: Long,
        targetQn: Int,
        epId: Long = 0L,
        excludeCodecIds: Set<Int> = emptySet()
    ): PlayStreamInfo {
        if (excludeCodecIds.isNotEmpty()) {
            return fetchPlayStreamNetwork(bvid, cid, targetQn, epId, excludeCodecIds)
        }
        val accountKey = core.authStorage.dedeUserId.ifBlank { "guest" }
        val key = "$accountKey:$bvid:$cid:$targetQn:$epId"
        return coalesceInFlight(apiScope, inFlightStreams, key) {
            fetchPlayStreamNetwork(bvid, cid, targetQn, epId, excludeCodecIds)
        }
    }

    private suspend fun fetchPlayStreamNetwork(
        bvid: String,
        cid: Long,
        targetQn: Int,
        epId: Long = 0L,
        excludeCodecIds: Set<Int> = emptySet()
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
            var root = JSONObject()
            for (attempt in 0..1) {
                val url = if (epId > 0L) {
                    "https://api.bilibili.com/pgc/player/web/playurl?ep_id=$epId&cid=$cid&qn=$targetQn&fnval=4048&fnver=0&fourk=1"
                } else {
                    try {
                        "https://api.bilibili.com/x/player/wbi/playurl?${core.wbiSigner.signParams(params)}"
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=$targetQn&fnval=4048&fnver=0&fourk=1"
                    }
                }
                root = core.httpClient.get(url).use { resp ->
                    JSONObject(resp.body?.string().orEmpty())
                }
                val code = root.optInt("code", -1)
                if (code == 0) break
                if (attempt == 0 && epId <= 0L && WbiSigner.isWbiRetryableCode(code)) {
                    core.wbiSigner.invalidate()
                    continue
                }
                throw IllegalStateException("获取播放地址失败: ${root.optString("message")}")
            }
            run {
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
                        val preferredCodec = core.authStorage.preferredCodecId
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
                            if (excludeCodecIds.isNotEmpty() && codecId in excludeCodecIds) continue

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
                        if (bestVideo == null) {
                            for (i in 0 until videos.length()) {
                                val cand = videos.optJSONObject(i) ?: continue
                                val cId = cand.optInt("codecid", 7)
                                if (cId !in excludeCodecIds && (cId == 7 || (cId == 12 && canHevc) || (cId == 13 && canAv1))) {
                                    bestVideo = cand
                                    if (cId == 7) break
                                }
                            }
                            if (bestVideo == null) bestVideo = videos.optJSONObject(0)
                        }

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
                        val chosenAudio = if (core.authStorage.preferDolbyAudio) {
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
                        val audioUrls = when {
                            chosenAudio != null && chosenAudio === dolbyAudio -> dolbyUrls
                            chosenAudio != null && chosenAudio === flacAudio -> flacUrls
                            else -> aacFallbackUrls
                        }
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
                                activeAudioIndex = activeAudioIndex,
                                codecId = chosenCodecId
                            )
                        }
                    }
                }

                val durl = data.optJSONArray("durl")?.optJSONObject(0)
                val durlList = mutableListOf<String>()
                val primaryDurl = durl?.optString("url").orEmpty()
                if (primaryDurl.isNotBlank()) durlList.add(primaryDurl)
                val durlBackups = durl?.optJSONArray("backup_url")
                if (durlBackups != null) {
                    for (i in 0 until durlBackups.length()) {
                        val u = durlBackups.optString(i)
                        if (u.isNotBlank() && !durlList.contains(u)) durlList.add(u)
                    }
                }
                if (durlList.isNotEmpty()) {
                    val orderedDurl = rankVodStreamUrls(durlList)
                    val q = data.optInt("quality", targetQn)
                    return@withContext PlayStreamInfo(
                        videoUrls = orderedDurl,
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
        return rankVodStreamUrls(list)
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
                val url = "https://api.bilibili.com/x/v2/dm/wbi/web/seg.so?${core.wbiSigner.signParams(params)}"
                core.httpClient.get(url).use { resp ->
                    if (!resp.isSuccessful) emptyList()
                    else ProtobufDanmakuParser.parseSegment(resp.body?.bytes() ?: ByteArray(0))
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())

            if (protoResult.isNotEmpty() || segmentIndex > 1) return@withContext protoResult
            ensureActive()
            fetchDanmakuXml(cid)
        }

    suspend fun fetchDanmakuXml(cid: Long): List<DanmakuItem> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://comment.bilibili.com/$cid.xml"
            core.httpClient.get(url).use { resp ->
                val rawBytes = resp.body?.bytes() ?: return@use emptyList()
                val xmlText = decompressDanmakuBytes(rawBytes)
                parseDanmakuXml(xmlText)
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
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
            val maxXmlBytes = 8 * 1024 * 1024
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    total += count
                    if (total > maxXmlBytes) break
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

    suspend fun sendDanmaku(aid: Long, cid: Long, msg: String, progressMs: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (core.authStorage.biliJct.isBlank() || msg.isBlank()) return@withContext false
            runCatching {
                core.httpClient.postForm(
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
                        "csrf" to core.authStorage.biliJct
                    )
                ).use { resp ->
                    JSONObject(resp.body?.string().orEmpty()).optInt("code", -1) == 0
                }
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
        }

    suspend fun fetchVideoshot(bvid: String): VideoshotMeta? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://api.bilibili.com/x/player/videoshot?bvid=$bvid&index=1"
            core.httpClient.get(url).use { resp ->
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONObject("data") ?: return@use null
                val imgArr = data.optJSONArray("image") ?: return@use null
                val idxArr = data.optJSONArray("index") ?: return@use null
                val urls = mutableListOf<String>()
                for (i in 0 until imgArr.length()) {
                    val u = core.normalizeUrl(imgArr.optString(i))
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
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    suspend fun fetchPlayerMeta(bvid: String, cid: Long): PlayerMeta = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext PlayerMeta(emptyList(), emptyList())
        runCatching {
            val query = core.wbiSigner.signParams(mapOf("bvid" to bvid, "cid" to cid.toString()))
            val url = "https://api.bilibili.com/x/player/wbi/v2?$query"
            core.httpClient.get(url).use { resp ->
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
                                    url = core.normalizeUrl(sUrl)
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(PlayerMeta(emptyList(), emptyList()))
    }

    suspend fun fetchOnlineTotal(bvid: String, cid: Long): String = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext ""
        val url = "https://api.bilibili.com/x/player/online/total?bvid=$bvid&cid=$cid"
        runCatching {
            core.httpClient.get(url).use { resp ->
                if (!resp.isSuccessful) return@use ""
                JSONObject(resp.body?.string().orEmpty()).optJSONObject("data")?.optString("total").orEmpty()
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault("")
    }

    suspend fun fetchCloudDanmakuFilters(): List<String> = withContext(Dispatchers.IO) {
        if (!core.authStorage.isLoggedIn()) return@withContext emptyList()
        val url = "https://api.bilibili.com/x/dm/filter/user"
        runCatching {
            core.httpClient.get(url).use { resp ->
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
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
    }
}
