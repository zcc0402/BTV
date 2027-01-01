package com.bililitetv.network

import com.bililitetv.data.AuthStorage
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Thin facade composing focused Bilibili domain APIs (Auth, Feed, Video, Live, Social).
 */
class BiliApi(
    authStorage: AuthStorage,
    httpClient: BiliHttpClient,
    wbiSigner: WbiSigner
) {
    private val core = BiliApiCore(authStorage, httpClient, wbiSigner)
    val auth = BiliAuthApi(core)
    val feed = BiliFeedApi(core)
    val social = BiliSocialApi(core)
    val video = BiliVideoApi(core, social)
    val live = BiliLiveApi(core)

    var onRiskControlAlert: ((code: Int, message: String) -> Unit)?
        get() = core.onRiskControlAlert
        set(value) { core.onRiskControlAlert = value }

    suspend fun ensureBuvid() = auth.ensureBuvid()
    suspend fun generateQrCode(): QrCodeData = auth.generateQrCode()
    suspend fun pollQrCode(qrcodeKey: String): QrPollResult = auth.pollQrCode(qrcodeKey)
    suspend fun checkCookieStatus(): CookieHealthStatus = auth.checkCookieStatus()
    suspend fun refreshUserProfile() = auth.refreshUserProfile()
    suspend fun fetchWebRecommendations(
        freshIdx: Int = 1,
        freshIdx1h: Int = freshIdx,
        pageSize: Int = 16,
        fetchRow: Int = 1,
        lastShowlist: String = ""
    ): List<VideoItem> = feed.fetchWebRecommendations(freshIdx, freshIdx1h, pageSize, fetchRow, lastShowlist)
    suspend fun fetchPopular(page: Int, pageSize: Int = 20): List<VideoItem> = feed.fetchPopular(page, pageSize)
    suspend fun fetchPartitionVideos(rid: Int, page: Int = 1): List<VideoItem> = feed.fetchPartitionVideos(rid, page)
    suspend fun fetchDynamicPortalUps(): List<Pair<Long, String>> = feed.fetchDynamicPortalUps()
    suspend fun fetchDynamicVideos(offset: String = "", hostMid: Long = 0L, filterType: String = "video"): DynamicFeedResult = feed.fetchDynamicVideos(offset, hostMid, filterType)
    suspend fun fetchHistory(maxId: Long = 0L, viewAt: Long = 0L): HistoryFeedResult = feed.fetchHistory(maxId, viewAt)
    suspend fun deleteHistoryItem(aid: Long): Boolean = feed.deleteHistoryItem(aid)
    suspend fun fetchToView(): List<VideoItem> = feed.fetchToView()
    suspend fun addToView(aid: Long): Boolean = feed.addToView(aid)
    suspend fun removeFromToView(aid: Long): Boolean = feed.removeFromToView(aid)
    suspend fun fetchFavFolders(rid: Long = 0L): List<FavFolder> = feed.fetchFavFolders(rid)
    suspend fun fetchCollectedFavFolders(): List<FavFolder> = feed.fetchCollectedFavFolders()
    suspend fun removeVideoFromFavFolder(aid: Long, folderId: Long): Boolean = feed.removeVideoFromFavFolder(aid, folderId)
    suspend fun addVideoToFavFolder(aid: Long, folderId: Long): Boolean = feed.addVideoToFavFolder(aid, folderId)
    suspend fun fetchFavSeasonVideos(seasonId: Long, page: Int = 1): List<VideoItem> = feed.fetchFavSeasonVideos(seasonId, page)
    suspend fun fetchFavVideos(mediaId: Long, page: Int = 1): List<VideoItem> = feed.fetchFavVideos(mediaId, page)
    suspend fun fetchFollowBangumi(page: Int = 1, followType: Int = 1): List<VideoItem> = feed.fetchFollowBangumi(page, followType)
    suspend fun fetchPgcIndex(seasonType: Int, page: Int = 1): List<VideoItem> = feed.fetchPgcIndex(seasonType, page)
    suspend fun fetchBangumiEpisodes(seasonId: Long): List<BangumiEpisode> = feed.fetchBangumiEpisodes(seasonId)
    suspend fun fetchFollowings(page: Int = 1, pageSize: Int = 20): List<VideoItem> = feed.fetchFollowings(page, pageSize)
    suspend fun fetchHotSearchWords(): List<String> = feed.fetchHotSearchWords()
    suspend fun fetchSearchSuggest(term: String): List<String> = feed.fetchSearchSuggest(term)
    suspend fun searchVideos(keyword: String, page: Int = 1, order: String = "totalrank"): List<VideoItem> = feed.searchVideos(keyword, page, order)
    suspend fun searchByType(
        keyword: String,
        searchType: String,
        page: Int = 1,
        order: String = "totalrank"
    ): List<VideoItem> = feed.searchByType(keyword, searchType, page, order)
    suspend fun fetchVideoDetail(bvid: String): VideoDetail = video.fetchVideoDetail(bvid)
    suspend fun fetchVideoTags(bvid: String): List<String> = video.fetchVideoTags(bvid)
    suspend fun fetchRelatedVideos(bvid: String): List<VideoItem> = video.fetchRelatedVideos(bvid)
    suspend fun likeVideo(aid: Long, like: Boolean = true): Boolean = video.likeVideo(aid, like)
    suspend fun fetchVideoInteractState(aid: Long, upMid: Long): VideoInteractState = coroutineScope {
        val t0 = System.currentTimeMillis()
        val baseDef = async { video.fetchVideoInteractState(aid, upMid) }
        val toViewDef = async {
            runCatching { feed.isInToView(aid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(false)
        }
        val state = baseDef.await().copy(inToView = toViewDef.await())
        runCatching {
            android.util.Log.i("BTV_PERF", "interact_state_ms=${(System.currentTimeMillis() - t0).coerceAtLeast(0L)} aid=$aid")
        }
        state
    }
    suspend fun coinVideo(aid: Long, multiply: Int = 1): Boolean = video.coinVideo(aid, multiply)
    suspend fun tripleVideo(aid: Long): Boolean = video.tripleVideo(aid)
    suspend fun reportHeartbeat(aid: Long, cid: Long, playedSec: Long) = video.reportHeartbeat(aid, cid, playedSec)
    suspend fun fetchPlayStream(
        bvid: String,
        cid: Long,
        targetQn: Int,
        epId: Long = 0L,
        excludeCodecIds: Set<Int> = emptySet()
    ): PlayStreamInfo = video.fetchPlayStream(bvid, cid, targetQn, epId, excludeCodecIds)
    suspend fun fetchSegmentedDanmaku(aid: Long, cid: Long, segmentIndex: Int): List<DanmakuItem> = video.fetchSegmentedDanmaku(aid, cid, segmentIndex)
    suspend fun fetchDanmakuXml(cid: Long): List<DanmakuItem> = video.fetchDanmakuXml(cid)
    suspend fun sendDanmaku(aid: Long, cid: Long, msg: String, progressMs: Long): Boolean = video.sendDanmaku(aid, cid, msg, progressMs)
    suspend fun fetchVideoshot(bvid: String): VideoshotMeta? = video.fetchVideoshot(bvid)
    suspend fun fetchPlayerMeta(bvid: String, cid: Long): PlayerMeta = video.fetchPlayerMeta(bvid, cid)
    suspend fun fetchOnlineTotal(bvid: String, cid: Long): String = video.fetchOnlineTotal(bvid, cid)
    suspend fun fetchCloudDanmakuFilters(): List<String> = video.fetchCloudDanmakuFilters()
    suspend fun fetchLiveAreaTabs(): List<LiveAreaTab> = live.fetchLiveAreaTabs()
    suspend fun fetchLiveRooms(
        followedOnly: Boolean,
        page: Int = 1,
        parentAreaId: Int = 0,
        sortType: String = "online"
    ): List<VideoItem> = live.fetchLiveRooms(followedOnly, page, parentAreaId, sortType)
    suspend fun fetchLiveHlsUrl(roomId: Long): String = live.fetchLiveHlsUrl(roomId)
    suspend fun fetchLiveDanmuInfo(roomId: Long): LiveDanmuInfo? = live.fetchLiveDanmuInfo(roomId)
    suspend fun fetchLiveStreamInfo(roomId: Long, targetQn: Int = 10000): LiveStreamInfo = live.fetchLiveStreamInfo(roomId, targetQn)
    suspend fun fetchUpLiveStatus(mid: Long): UpLiveStatus = live.fetchUpLiveStatus(mid)
    suspend fun fetchHotComments(aid: Long): List<CommentItem> = social.fetchHotComments(aid)
    suspend fun fetchCommentsPage(aid: Long, nextCursor: Int = 0, sortMode: Int = 3): CommentPageResult = social.fetchCommentsPage(aid, nextCursor, sortMode)
    suspend fun fetchSubReplies(aid: Long, rootRpid: Long, page: Int = 1): List<CommentItem> = social.fetchSubReplies(aid, rootRpid, page)
    suspend fun likeComment(aid: Long, rpid: Long): Boolean = social.likeComment(aid, rpid)
    suspend fun checkFollowing(mid: Long): Boolean = social.checkFollowing(mid)
    suspend fun modifyFollow(mid: Long, follow: Boolean): Boolean = social.modifyFollow(mid, follow)
    suspend fun fetchUpSpaceVideos(mid: Long, page: Int = 1, order: String = "pubdate"): List<VideoItem> = social.fetchUpSpaceVideos(mid, page, order)
    suspend fun fetchUpSpaceArticles(mid: Long, page: Int = 1): List<VideoItem> = social.fetchUpSpaceArticles(mid, page)
    suspend fun fetchUpSpaceDynamics(mid: Long, offset: String = ""): DynamicFeedResult = social.fetchUpSpaceDynamics(mid, offset)
    suspend fun fetchDynamicDetail(opusId: String): ArticleDetail? = social.fetchDynamicDetail(opusId)
    suspend fun fetchArticleDetail(cvId: String): ArticleDetail? = social.fetchArticleDetail(cvId)
}
