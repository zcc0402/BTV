package com.bililitetv.model

data class VideoItem(
    val bvid: String,
    val aid: Long,
    val cid: Long,
    val title: String,
    val coverUrl: String,
    val author: String,
    val durationSec: Int,
    val viewCount: Long,
    val progressSec: Int = 0,
    val roomId: Long = 0L,
    val seasonId: Long = 0L,
    val upMid: Long = 0L,
    val avatarUrl: String = "",
    val recommendReason: String = "",
    val pubDateSec: Long = 0L
)

data class VideoPage(
    val cid: Long,
    val page: Int,
    val partTitle: String,
    val durationSec: Int
)

data class VideoDetail(
    val bvid: String,
    val aid: Long,
    val cid: Long,
    val title: String,
    val desc: String,
    val coverUrl: String,
    val author: String,
    val upMid: Long,
    val viewCount: Long,
    val danmakuCount: Long,
    val likeCount: Long,
    val pages: List<VideoPage>,
    val seasonTitle: String = "",
    val seasonEpisodes: List<BangumiEpisode> = emptyList(),
    val pubDateSec: Long = 0L,
    val upAvatarUrl: String = ""
)

data class CommentImage(
    val url: String,
    val width: Int = 0,
    val height: Int = 0
)

enum class CommentLinkType {
    VIDEO, TIMESTAMP, SPACE, LIVE, ARTICLE, DYNAMIC, WEB
}

data class CommentLink(
    val type: CommentLinkType,
    val label: String,
    val target: String,
    val url: String = ""
)

data class ArticleBlock(
    val isImage: Boolean,
    val text: String = "",
    val imageUrl: String = "",
    val isHeading: Boolean = false,
    val isQuote: Boolean = false
)

data class VideoInteractState(
    val liked: Boolean = false,
    val coins: Int = 0,
    val favoured: Boolean = false,
    val followingUp: Boolean = false,
    val inToView: Boolean = false
)

data class ArticleDetail(
    val title: String,
    val author: String,
    val authorMid: Long = 0L,
    val publishTime: String = "",
    val sourceUrl: String = "",
    val blocks: List<ArticleBlock> = emptyList()
)

data class CommentItem(
    val rpid: Long,
    val author: String,
    val content: String,
    val likes: Int,
    val replyCount: Int = 0,
    val isTop: Boolean = false,
    val upLiked: Boolean = false,
    val ctimeSec: Long = 0L,
    val images: List<CommentImage> = emptyList(),
    val previewReplies: List<CommentItem> = emptyList(),
    val mid: Long = 0L,
    val avatar: String = "",
    val level: Int = 0,
    val links: List<CommentLink> = emptyList(),
    val isVip: Boolean = false,
    val vipLabel: String = "",
    val ipLocation: String = "",
    val emotes: Map<String, String> = emptyMap()
)

data class CommentPageResult(
    val items: List<CommentItem>,
    val nextCursor: Int,
    val isEnd: Boolean
)

data class FavFolder(
    val id: Long,
    val title: String,
    val mediaCount: Int,
    val isCollected: Boolean = false,
    val isSeason: Boolean = false,
    val containsVideo: Boolean = false
)

data class LiveAreaTab(
    val parentAreaId: Int,
    val name: String,
    val followedOnly: Boolean = false,
    val sortType: String = "online"
)

data class AudioTrackOption(
    val label: String,
    val urls: List<String>
)

data class PlayStreamInfo(
    val videoUrls: List<String>,
    val audioUrls: List<String>,
    val fallbackAudioUrls: List<String> = emptyList(),
    val qualityLabel: String,
    val actualQn: Int,
    val availableQns: List<Int>,
    val isDash: Boolean,
    val audioTracks: List<AudioTrackOption> = emptyList(),
    val activeAudioIndex: Int = 0,
    val codecId: Int = 7
)

class AuthExpiredException(message: String) : IllegalStateException(message)

data class VideoshotMeta(
    val imageUrls: List<String>,
    val xLen: Int,
    val yLen: Int,
    val xSize: Int,
    val ySize: Int,
    val timestampsSec: IntArray
)

data class LiveDanmuInfo(
    val wsUrl: String,
    val token: String
)

data class SubtitleTrack(
    val lang: String,
    val langDoc: String,
    val url: String
)

data class SubtitleCue(
    val fromSec: Double,
    val toSec: Double,
    val content: String
)

data class VideoChapter(
    val title: String,
    val fromSec: Int,
    val toSec: Int
)

data class PlayerMeta(
    val subtitles: List<SubtitleTrack>,
    val chapters: List<VideoChapter>,
    val lastPlayTimeMs: Long = 0L,
    val lastPlayCid: Long = 0L
)

data class LiveStreamInfo(
    val url: String,
    val currentQn: Int,
    val availableQns: List<Int>,
    val uid: Long,
    val uname: String,
    val title: String,
    val urls: List<String> = emptyList(),
    val liveStatus: Int = 1
)

data class UpLiveStatus(
    val isLive: Boolean,
    val roomId: Long = 0L,
    val title: String = "",
    val coverUrl: String = ""
)

data class CookieHealthStatus(
    val loggedIn: Boolean,
    val needsRefresh: Boolean,
    val uname: String = "",
    val message: String = ""
)

class BiliRiskControlException(val code: Int, message: String) : IllegalStateException(message)

data class QrCodeData(
    val url: String,
    val qrcodeKey: String
)

enum class QrPollState {
    WAITING_SCAN,
    SCANNED_WAITING_CONFIRM,
    EXPIRED,
    SUCCESS,
    ERROR
}

data class QrPollResult(
    val state: QrPollState,
    val message: String
)

data class SkipSegment(
    val startSec: Double,
    val endSec: Double,
    val category: String
)

data class DanmakuItem(
    val timeSec: Double,
    val mode: Int,
    val color: Int,
    val text: String,
    val senderUid: Long = 0L,
    val senderName: String = ""
)

data class SavedAccount(
    val uid: String,
    val uname: String,
    val sessdata: String,
    val biliJct: String
)

data class DynamicFeedResult(
    val items: List<VideoItem>,
    val nextOffset: String
)

data class HistoryFeedResult(
    val items: List<VideoItem>,
    val maxId: Long,
    val viewAt: Long
)

data class BangumiEpisode(
    val epId: Long,
    val aid: Long,
    val bvid: String,
    val cid: Long,
    val title: String,
    val coverUrl: String = ""
)
