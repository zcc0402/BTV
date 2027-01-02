package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.bililitetv.model.VideoItem
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import coil.imageLoader
import coil.load
import androidx.annotation.OptIn
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import android.media.audiofx.LoudnessEnhancer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityPlayerBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.model.DanmakuItem
import com.bililitetv.model.PlayStreamInfo
import com.bililitetv.model.SkipSegment
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.SponsorBlockApi
import com.bililitetv.network.WbiSigner
import com.bililitetv.util.CrashLogger
import androidx.media3.common.C
import androidx.media3.ui.AspectRatioFrameLayout
import com.bililitetv.model.VideoChapter
import com.bililitetv.util.DanmakuFilter
import com.bililitetv.util.PlayerStatsFormatter
import com.bililitetv.util.SubtitleManager
import com.bililitetv.util.VideoshotPreviewer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        internal fun formatMsFast(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            val sb = StringBuilder(8)
            if (h > 0L) {
                sb.append(h).append(':')
            }
            if (m < 10L) sb.append('0')
            sb.append(m).append(':')
            if (s < 10L) sb.append('0')
            sb.append(s)
            return sb.toString()
        }
        internal fun danmakuLookaheadSegment(posSec: Double, durationSec: Double): Int? {
            if (posSec < 0.0) return null
            val posInt = posSec.toInt()
            val curSeg = (posInt / 360) + 1
            if (posInt % 360 < 330) return null
            val nextSeg = curSeg + 1
            if (durationSec > 0.0 && (nextSeg - 1) * 360.0 >= durationSec) return null
            return nextSeg
        }
        /**
         * Resolves whether ExoPlayer should start immediately or defer play() to onStart().
         * Prevents cached/prefetched streams resolved during onCreate (before STARTED) from
         * staying paused on frame 1 and requiring a second Play click.
         */
        internal fun resolveAutoPlayStart(autoPlay: Boolean, isStarted: Boolean): Pair<Boolean, Boolean> {
            if (!autoPlay) return false to false
            return if (isStarted) true to false else false to true
        }
        internal fun shouldUseRightSheetForSpeed(fromQuickMenu: Boolean, isControllerVisible: Boolean): Boolean =
            fromQuickMenu || !isControllerVisible
        const val EXTRA_BVID = "extra_bvid"
        const val EXTRA_AID = "extra_aid"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_AUTHOR = "extra_author"
        const val EXTRA_COVER = "extra_cover"
        const val EXTRA_BVIDS = "extra_bvids"
        const val EXTRA_AIDS = "extra_aids"
        const val EXTRA_EP_IDS = "extra_ep_ids"
        const val EXTRA_CIDS = "extra_cids"
        const val EXTRA_PART_TITLES = "extra_part_titles"
        const val EXTRA_PART_INDEX = "extra_part_index"
        const val EXTRA_START_SEC = "extra_start_sec"
        const val EXTRA_PUB_DATE_SEC = "extra_pub_date_sec"
        const val EXTRA_TV_CHANNEL_MODE = "extra_tv_channel_mode"
    }

    internal lateinit var binding: ActivityPlayerBinding
    internal lateinit var authStorage: AuthStorage
    internal lateinit var biliApi: BiliApi
    internal val sponsorBlockApi get() = BiliApp.sponsorBlockApi
    internal lateinit var sidebarCommentAdapter: CommentAdapter

    internal var player: ExoPlayer? = null
    internal var bvid: String = ""
    internal var aid: Long = 0L
    internal var authorName: String = ""
    internal var pubDateSec: Long = 0L
    internal var currentCoverUrl: String = ""
    internal var wasPlayingBeforeStop: Boolean = false
    internal var bvids: Array<String> = emptyArray()
    internal var aids: LongArray = longArrayOf()
    internal var epIds: LongArray = longArrayOf()
    internal var cids: LongArray = longArrayOf()
    internal var partTitles: Array<String> = emptyArray()
    internal var partCovers: Array<String> = emptyArray()
    internal var currentPartIndex: Int = 0

    internal var currentStreamInfo: PlayStreamInfo? = null
    internal var cdnIndex = 0
    internal var usingFallbackAudio = false
    internal lateinit var videoshotPreviewer: VideoshotPreviewer
    internal var upMid: Long = 0L
    internal lateinit var subtitleManager: SubtitleManager
    internal var chapters: List<VideoChapter> = emptyList()
    internal var relatedVideos: List<VideoItem> = emptyList()
    internal var latestDanmakuItems: List<com.bililitetv.model.DanmakuItem> = emptyList()
    internal val heatmapRawSegments = LinkedHashMap<Int, FloatArray>()
    internal var heatmapDataVersion: Long = 0L
    internal var heatmapRenderedVersion: Long = -1L
    internal var heatmapRenderedDurSec: Double = 0.0
    internal var heatmapComputeJob: Job? = null
    internal var heatmapBackfillJob: Job? = null
    internal var heatmapBackfillStartedForGen: Long = -1L
    internal var isTempFastForwardActive: Boolean = false
    internal var speedBeforeTempFastForward: Float = 1.0f
    internal var okLongPressJob: Job? = null
    internal var pendingOkShortToggle: Boolean = false
    internal var audioFadeJob: Job? = null
    internal var resumeRestartExpireAt: Long = 0L
    internal var prefetchNextJob: Job? = null
    private val previousVideoStack = ArrayDeque<VideoItem>()
    internal var shelfFocusPrefetchJob: Job? = null
    private val prefetchedShelfCovers = LinkedHashSet<String>()
    internal val prefetchedStreams = LinkedHashMap<String, Pair<Long, PlayStreamInfo>>()
    private val playerRelatedSeenBvids = LinkedHashSet<String>()
    private var isLoadingMorePlayerRelated = false
    private var playerRelatedHasMore = true
    internal lateinit var miniRelatedAdapter: MiniRelatedAdapter
    // 0 = related, 1 = episodes, 2 = UP more videos
    internal var shelfTabMode = 0
    internal var upMoreVideos: List<VideoItem> = emptyList()
    internal var upMoreVideosMid: Long = 0L
    internal var activeAudioTrackIndex = 0
    internal var upNextDismissedForCurrent = false
    internal var lastUpNextSecShown = -1
    internal var cloudDanmakuFilters: List<String> = emptyList()
    internal var onlineWatchingText: String = ""
    internal var showStatsOverlay = false
    internal var isAudioOnlyMode = false
    internal var isScrubbing = false
    internal var scrubTargetMs = 0L
    internal var scrubAccumDeltaSec = 0L
    internal var scrubKeyHeld = false
    private var seekPerfStartMs: Long = 0L
    private var seekPerfTargetSec: Int = 0
    internal var isTvChannelMode = false
    internal var pendingSkipIntroSec = 0
    internal var pendingCloudResumeMs = 0L
    internal var commentSortMode = 3 // 3=热度, 2=最新
    internal var sidebarCommentCursor = 0
    internal var sidebarCommentsEnd = false
    internal var sidebarCommentsLoading = false
    internal var partSessionGen: Long = 0L
    private var loadPartStartedAtMs: Long = 0L
    private var perfLoggedReadyForGen: Long = -1L
    internal var loadPartJob: Job? = null
    internal var metaLoadJob: Job? = null
    internal var onlineLoadJob: Job? = null
    internal var videoshotLoadJob: Job? = null
    internal var sponsorLoadJob: Job? = null
    internal var relatedLoadJob: Job? = null
    internal var upVideosLoadJob: Job? = null
    internal var interactModalJob: Job? = null
    internal lateinit var danmakuCoordinator: com.bililitetv.ui.player.PlayerDanmakuCoordinator
    internal var commentsLoadJob: Job? = null
    internal var hasRefreshedExpiredStream = false
    private val bufferingTimeoutMs = 5500L
    private val bufferingWatchdogRunnable = Runnable {
        val exo = player ?: return@Runnable
        if (exo.playbackState != Player.STATE_BUFFERING || !exo.playWhenReady) return@Runnable
        val info = currentStreamInfo ?: return@Runnable
        val posSec = (exo.currentPosition / 1000L).toInt().coerceAtLeast(0)
        if (cdnIndex + 1 < info.videoUrls.size) {
            cdnIndex += 1
            binding.layoutPlayerLoading.visibility = View.VISIBLE
            binding.tvPlayerStatus.text = "当前线路卡顿，自动切换备用线路 ${cdnIndex + 1}/${info.videoUrls.size}…"
            showNotice("线路卡顿，已自动切换备用线路 (${cdnIndex + 1}/${info.videoUrls.size})")
            startExoPlayback(info, posSec, autoPlay = true)
        } else if (!hasRefreshedExpiredStream) {
            hasRefreshedExpiredStream = true
            binding.layoutPlayerLoading.visibility = View.VISIBLE
            binding.tvPlayerStatus.text = "正在重新获取可用线路…"
            showNotice("线路无响应，正在自动刷新流地址…")
            loadPart(currentPartIndex, resumeSec = posSec, autoPlay = true)
        }
    }
    internal val failedCodecIdsForCurrent = mutableSetOf<Int>()
    internal var decodeFallbackCount = 0
    internal var lastStatsUpdateMs = 0L

    internal var seekPreviewJob: Job? = null
    internal val hideSeekPreviewRunnable = Runnable { binding.layoutSeekPreview.visibility = View.GONE }
    internal var sponsorSegments: List<SkipSegment> = emptyList()
    internal val skippedSegmentKeys = HashSet<String>()
    internal var lastSponsorUndoMs = -1L
    internal var lastSponsorUndoExpireAt = 0L

    internal var availableQns: List<Int> = listOf(120, 116, 80, 64)
    internal var currentQn: Int = 120
    internal var currentQualityLabel: String = ""

    internal val speedSteps = floatArrayOf(
        0.5f, 0.75f, 1.0f, 1.1f, 1.25f, 1.4f, 1.5f, 1.6f, 1.75f, 2.0f, 2.25f, 2.5f, 3.0f, 3.5f, 4.0f
    )
    internal val quickSpeedPresets = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f, 4.0f)
    internal var speedIndex = 2
    internal var lastFocusedCtrlBtnId: Int = View.NO_ID
    internal var lastFocusedQuickMenuBtnId: Int = View.NO_ID
    internal var lastShelfRenderKey: String = ""
    internal var loudnessEnhancer: LoudnessEnhancer? = null
    internal var boostLevelIndex = 0
    internal val boostGainMb = intArrayOf(0, 600, 1200)
    internal var tickJob: Job? = null
    internal var heartbeatJob: Job? = null
    internal var lastBackPressMs = 0L
    internal var sleepTimerJob: Job? = null
    internal var sleepMode: Int = 0 // 0=off, -1=end of episode, >0=minutes
    internal var sleepEndRealtimeMs: Long = 0L
    internal var abLoopStartMs: Long = -1L
    internal var abLoopEndMs: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi
        videoshotPreviewer = VideoshotPreviewer(BiliApp.httpClient)
        subtitleManager = SubtitleManager(BiliApp.httpClient)
        danmakuCoordinator = com.bililitetv.ui.player.PlayerDanmakuCoordinator(lifecycleScope, biliApi)
        if (authStorage.danmakuCloudBlockEnabled) {
            lifecycleScope.launch {
                cloudDanmakuFilters = runCatching { biliApi.fetchCloudDanmakuFilters() }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrDefault(emptyList())
            }
        }

        bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        aid = intent.getLongExtra(EXTRA_AID, 0L)
        authorName = intent.getStringExtra(EXTRA_AUTHOR).orEmpty()
        pubDateSec = intent.getLongExtra(EXTRA_PUB_DATE_SEC, 0L)
        bvids = intent.getStringArrayExtra(EXTRA_BVIDS) ?: emptyArray()
        aids = intent.getLongArrayExtra(EXTRA_AIDS) ?: longArrayOf()
        epIds = intent.getLongArrayExtra(EXTRA_EP_IDS) ?: longArrayOf()
        cids = intent.getLongArrayExtra(EXTRA_CIDS) ?: longArrayOf()
        partTitles = intent.getStringArrayExtra(EXTRA_PART_TITLES) ?: emptyArray()
        currentPartIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0).coerceAtLeast(0)
        val startSec = intent.getIntExtra(EXTRA_START_SEC, 0)
        isTvChannelMode = intent.getBooleanExtra(EXTRA_TV_CHANNEL_MODE, false)
        currentQn = authStorage.preferredQn
        if (authStorage.rememberPlaybackSpeed) {
            val saved = authStorage.lastPlaybackSpeed
            speedIndex = speedSteps.indices.minByOrNull { kotlin.math.abs(speedSteps[it] - saved) } ?: 2
        }

        if (bvid.isBlank()) {
            finish()
            return
        }

        binding.tvPlayerTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val initCover = intent.getStringExtra(EXTRA_COVER).orEmpty()
        currentCoverUrl = initCover
        if (isTvChannelMode && initCover.isNotBlank()) showChannelBackdrop(initCover)
        if (isTvChannelMode) {
            showNotice("随心看 · 上/下键切换视频 · 确定键呼出控制栏")
        }
        binding.btnCtrlNextChannel.visibility = if (isTvChannelMode) View.VISIBLE else View.GONE
        binding.btnCtrlNextChannel.setOnClickListener {
            hideCustomController()
            zapChannel(+1)
        }
        applyDanmakuStyleFromPrefs()
        binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
        binding.tvSubtitle.textSize = authStorage.subtitleTextSizeSp
        binding.tvPlayerClock.visibility = if (authStorage.showClockEnabled) View.VISIBLE else View.GONE
        binding.layoutCommentSidebar.alpha = authStorage.playerSidebarAlpha

        sidebarCommentAdapter = CommentAdapter(
            onCommentClick = { comment -> showSidebarSubReplies(comment) },
            onAvatarClick = { comment ->
                CommentThreadDialog.showCommenterActionDock(
                    activity = this,
                    biliApi = biliApi,
                    aid = aid,
                    comment = comment,
                    onOpenReplies = { showSidebarSubReplies(comment) }
                )
            },
            onImageClick = { comment ->
                if (comment.images.isNotEmpty()) ImagePreviewDialog.show(this, comment.images)
            },
            onNearEnd = { loadPlayerSidebarComments(reset = false) }
        )
        binding.rvPlayerComments.layoutManager = LinearLayoutManager(this)
        binding.rvPlayerComments.adapter = sidebarCommentAdapter
        (binding.rvPlayerComments.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        miniRelatedAdapter = MiniRelatedAdapter(
            onClick = { item ->
                setRelatedShelfVisible(false)
                if (shelfTabMode == 1 && item.cid > 0L) {
                    val idx = cids.indexOf(item.cid)
                    if (idx >= 0) {
                        currentPartIndex = idx
                        if (bvids.isNotEmpty() && item.title.isNotBlank()) binding.tvPlayerTitle.text = item.title
                        loadPart(idx, resumeSec = 0)
                        return@MiniRelatedAdapter
                    }
                }
                if (isTvChannelMode && shelfTabMode == 0) {
                    val jumped = BiliApp.tvChannelFeed.jumpToBvid(item.bvid)
                    if (jumped != null) {
                        switchToChannelItem(jumped)
                        return@MiniRelatedAdapter
                    }
                }
                switchToVideoInPlace(item)
            },
            onNearEnd = {
                if (shelfTabMode == 0) {
                    if (isTvChannelMode) {
                        lifecycleScope.launch {
                            BiliApp.tvChannelFeed.ensureBufferAndPrefetch(biliApi, currentQn)
                            if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 0) {
                                refreshRelatedShelfContent()
                            }
                        }
                    } else {
                        loadMorePlayerRelatedVideos()
                    }
                }
            },
            onItemFocusedAt = { item, pos ->
                prefetchShelfCoversAhead(pos)
                scheduleShelfFocusStreamPrefetch(item)
            }
        )
        binding.rvPlayerRelated.layoutManager = GridLayoutManager(this, 4).apply {
            initialPrefetchItemCount = 8
        }
        binding.rvPlayerRelated.setHasFixedSize(true)
        binding.rvPlayerRelated.setItemViewCacheSize(12)
        binding.rvPlayerRelated.adapter = miniRelatedAdapter
        (binding.rvPlayerRelated.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        val switchShelfTab: (Int) -> Unit = { mode ->
            if (shelfTabMode != mode) {
                shelfTabMode = mode
                refreshRelatedShelfContent()
            }
            if (mode == 2 && upMid > 0L && (upMoreVideosMid != upMid || upMoreVideos.isEmpty())) {
                val targetMid = upMid
                upVideosLoadJob?.cancel()
                upVideosLoadJob = lifecycleScope.launch {
                    val list = runCatching { biliApi.fetchUpSpaceVideos(targetMid, page = 1) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(emptyList())
                    if (isFinishing || isDestroyed) return@launch
                    if (upMid == targetMid) {
                        upMoreVideosMid = targetMid
                        upMoreVideos = list.filter { it.bvid != bvid }
                        if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 2) {
                            refreshRelatedShelfContent()
                        }
                    }
                }
            }
        }
        listOf(
            binding.btnShelfTabRelated to 0,
            binding.btnShelfTabEpisodes to 1,
            binding.btnShelfTabUpVideos to 2
        ).forEach { (tabBtn, mode) ->
            tabBtn.setOnClickListener { switchShelfTab(mode) }
            tabBtn.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) switchShelfTab(mode)
            }
        }
        binding.btnUpNextNow.setOnClickListener {
            hideUpNextOverlay()
            handlePlaybackEnded()
        }
        androidx.core.widget.ImageViewCompat.setImageTintList(
            binding.btnUpNextCancel,
            android.content.res.ColorStateList.valueOf(0xFFE5E5EA.toInt())
        )
        binding.btnUpNextCancel.setOnFocusChangeListener { _, hasFocus ->
            androidx.core.widget.ImageViewCompat.setImageTintList(
                binding.btnUpNextCancel,
                android.content.res.ColorStateList.valueOf(
                    if (hasFocus) 0xFF111114.toInt() else 0xFFE5E5EA.toInt()
                )
            )
        }
        binding.btnUpNextCancel.setOnClickListener {
            upNextDismissedForCurrent = true
            hideUpNextOverlay()
            showNotice("已取消本次自动连播")
        }

        setupQuickMenu()
        setupBackNavigation()
        initPlayer()
        loadPart(currentPartIndex, resumeSec = startSec)
    }

    internal fun setupQuickMenu() {
        // Top 2x2 high-frequency quick tiles (always reachable first)
        binding.btnQuickQuality.setOnClickListener {
            lastFocusedQuickMenuBtnId = it.id
            setQuickMenuVisible(false)
            showQualityPicker(fromQuickMenu = true)
        }
        binding.btnQuickSpeed.setOnClickListener {
            lastFocusedQuickMenuBtnId = it.id
            setQuickMenuVisible(false)
            showSpeedPicker(fromQuickMenu = true)
        }
        binding.btnQuickDanmaku.setOnClickListener {
            lastFocusedQuickMenuBtnId = it.id
            authStorage.danmakuEnabled = !authStorage.danmakuEnabled
            binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
            updateMenuLabels()
            showNotice(if (authStorage.danmakuEnabled) "弹幕已开启" else "弹幕已关闭")
        }
        binding.btnQuickSubtitle.setOnClickListener {
            lastFocusedQuickMenuBtnId = it.id
            setQuickMenuVisible(false)
            showSubtitlePicker(fromQuickMenu = true)
        }

        // Streamlined single-layer right-side settings drawer (OK or Left/Right direct adjustment)
        binding.btnQuickResize.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickResize.id, +1) }
        binding.btnQuickBoost.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickBoost.id, +1) }
        binding.btnQuickPlayEnd.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickPlayEnd.id, +1) }
        binding.btnQuickSleep.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickSleep.id, +1) }
        binding.btnQuickDmSize.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickDmSize.id, +1) }
        binding.btnQuickDmAlpha.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickDmAlpha.id, +1) }
        binding.btnQuickDmArea.setOnClickListener { handleQuickMenuAdjust(binding.btnQuickDmArea.id, +1) }

        binding.btnPlayerDanmakuSettings.setOnClickListener { showDanmakuSettingsModal() }
        binding.btnPlayerAudioTrack.setOnClickListener { showAudioTrackPicker() }
        binding.btnPlayerChapter.setOnClickListener { showChapterPicker() }

        binding.btnPlayerSendDanmaku.setOnClickListener { showSendDanmakuModal() }
        binding.btnPlayerAudioOnly.setOnClickListener {
            setQuickMenuVisible(false)
            toggleAudioOnlyMode(true)
        }
        binding.btnPlayerMore.setOnClickListener { showMorePlayerSettingsModal() }
        binding.btnPlayerDetail.setOnClickListener {
            setQuickMenuVisible(false)
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_BVID, bvid)
                    putExtra(DetailActivity.EXTRA_TITLE, binding.tvPlayerTitle.text.toString())
                    putExtra(DetailActivity.EXTRA_AUTHOR, authorName)
                }
            )
        }

        // Remember last focused item in quick menu across open/close cycles
        listOf(
            binding.btnQuickQuality, binding.btnQuickSpeed, binding.btnQuickSubtitle, binding.btnPlayerAudioTrack,
            binding.btnQuickResize, binding.btnQuickPlayEnd, binding.btnQuickBoost, binding.btnQuickSleep,
            binding.btnQuickDanmaku, binding.btnQuickDmSize, binding.btnQuickDmAlpha, binding.btnQuickDmArea,
            binding.btnPlayerSendDanmaku, binding.btnPlayerDanmakuSettings,
            binding.btnPlayerChapter, binding.btnPlayerAudioOnly, binding.btnPlayerDetail, binding.btnPlayerMore
        ).forEach { btn ->
            btn.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus && binding.layoutQuickMenu.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
                    lastFocusedQuickMenuBtnId = v.id
                }
                v.animate().cancel()
                val s = if (hasFocus) 1.02f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(90L).start()
            }
        }

        // Bottom icon-first quick-action bar (explicitly persist focus id on click as well)
        binding.btnCtrlQuality.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            showQualityPicker()
        }
        binding.btnCtrlSpeed.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            showSpeedPicker()
        }
        binding.btnCtrlEpisodes.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            showEpisodePicker()
        }
        binding.btnCtrlSubtitle.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            showSubtitlePicker()
        }
        binding.btnCtrlDanmaku.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            authStorage.danmakuEnabled = !authStorage.danmakuEnabled
            binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
            updateMenuLabels()
            binding.tvCtrlFocusHint.text = if (authStorage.danmakuEnabled) "弹幕：已开启" else "弹幕：已关闭"
            scheduleQuickBarIdleHide()
        }
        binding.btnCtrlInteract.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            showInteractModal()
        }
        binding.btnCtrlComments.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            toggleCommentSidebar()
        }
        binding.btnCtrlUpSpace.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            if (upMid > 0L) {
                startActivity(
                    Intent(this, SpaceActivity::class.java).apply {
                        putExtra(SpaceActivity.EXTRA_MID, upMid)
                        putExtra(SpaceActivity.EXTRA_NAME, authorName)
                    }
                )
            } else {
                showNotice("正在获取 UP 主信息，请稍后再试")
            }
        }
        binding.btnCtrlDetail.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            player?.pause()
            startActivity(
                Intent(this, DetailActivity::class.java).apply {
                    putExtra(DetailActivity.EXTRA_BVID, bvid)
                    putExtra(DetailActivity.EXTRA_TITLE, binding.tvPlayerTitle.text.toString())
                    putExtra(DetailActivity.EXTRA_AUTHOR, authorName)
                }
            )
        }
        binding.btnCtrlMore.setOnClickListener {
            lastFocusedCtrlBtnId = it.id
            hideCustomController()
            setQuickMenuVisible(true)
        }

        val quickHints = listOf(
            binding.btnCtrlNextChannel to "下一条",
            binding.btnCtrlQuality to "切换画质",
            binding.btnCtrlSpeed to "播放倍速",
            binding.btnCtrlDanmaku to "弹幕开关",
            binding.btnCtrlSubtitle to "字幕",
            binding.btnCtrlEpisodes to "选集 / 待播",
            binding.btnCtrlInteract to "点赞 · 三连",
            binding.btnCtrlComments to "评论区",
            binding.btnCtrlUpSpace to "UP 主空间",
            binding.btnCtrlDetail to "视频详情页",
            binding.btnCtrlMore to "更多设置"
        )
        quickHints.forEach { (btn, label) ->
            btn.setOnFocusChangeListener { v, hasFocus ->
                refreshQuickBarIconAlpha()
                if (hasFocus && binding.layoutCtrlQuickBar.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
                    lastFocusedCtrlBtnId = v.id
                    scheduleQuickBarIdleHide()
                    val dynamicLabel = when (v.id) {
                        binding.btnCtrlDanmaku.id -> if (authStorage.danmakuEnabled) "弹幕：已开启" else "弹幕：已关闭"
                        binding.btnCtrlSubtitle.id -> {
                            val activeSub = subtitleManager.activeTrack
                            when {
                                activeSub != null -> "字幕：${activeSub.langDoc}"
                                subtitleManager.tracks.isEmpty() -> "字幕：无可用"
                                else -> "字幕：已关闭"
                            }
                        }
                        binding.btnCtrlQuality.id -> "画质：${currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) }}"
                        binding.btnCtrlSpeed.id -> "倍速：${speedSteps.getOrElse(speedIndex) { 1.0f }}×"
                        else -> label
                    }
                    binding.tvCtrlFocusHint.text = dynamicLabel
                    binding.tvCtrlFocusHint.visibility = View.VISIBLE
                    binding.tvCtrlFocusHint.post {
                        if (isFinishing || isDestroyed || !v.isAttachedToWindow) return@post
                        val anchorParent = binding.layoutCtrlHintAnchor
                        if (anchorParent.width > 0 && v.width > 0) {
                            val parentLoc = IntArray(2)
                            val btnLoc = IntArray(2)
                            anchorParent.getLocationInWindow(parentLoc)
                            v.getLocationInWindow(btnLoc)
                            val centerX = (btnLoc[0] - parentLoc[0]) + v.width / 2f
                            val hintW = binding.tvCtrlFocusHint.width.toFloat()
                            val maxX = (anchorParent.width - hintW).coerceAtLeast(0f)
                            binding.tvCtrlFocusHint.translationX = (centerX - hintW / 2f).coerceIn(0f, maxX)
                        }
                    }
                } else if (!isFocusInCtrlQuickBar()) {
                    binding.tvCtrlFocusHint.visibility = View.INVISIBLE
                }
            }
        }

        binding.btnCommentSort.setOnClickListener {
            commentSortMode = if (commentSortMode == 3) 2 else 3
            binding.btnCommentSort.text = if (commentSortMode == 3) "按热度" else "按最新"
            loadPlayerSidebarComments()
        }
        updateMenuLabels()
    }

    internal fun handleQuickMenuAdjust(viewId: Int, delta: Int): Boolean {
        when (viewId) {
            binding.btnQuickSpeed.id -> {
                val n = speedSteps.size
                speedIndex = (speedIndex + delta + n) % n
                val sp = speedSteps[speedIndex]
                applyPlaybackSpeed(sp)
                showNotice("播放倍速 ${sp}×")
            }
            binding.btnQuickDanmaku.id -> {
                authStorage.danmakuEnabled = !authStorage.danmakuEnabled
                binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
                showNotice(if (authStorage.danmakuEnabled) "弹幕已开启" else "弹幕已关闭")
            }
            binding.btnQuickResize.id -> {
                authStorage.videoResizeMode = (authStorage.videoResizeMode + delta + 3) % 3
                applyResizeMode()
                showNotice("画面比例：${resizeModeLabel()}")
            }
            binding.btnQuickBoost.id -> {
                val n = boostGainMb.size
                boostLevelIndex = (boostLevelIndex + delta + n) % n
                applyLoudnessBoost()
                val label = when (boostLevelIndex) {
                    1 -> "音量增强 +6dB"
                    2 -> "音量增强 +12dB"
                    else -> "音量增强已关闭"
                }
                showNotice(label)
            }
            binding.btnQuickPlayEnd.id -> {
                authStorage.playEndMode = (authStorage.playEndMode + delta + 3) % 3
                applyPlayEndMode()
                showNotice("播完行为：${authStorage.playEndModeLabel()}")
            }
            binding.btnQuickSleep.id -> {
                val modes = intArrayOf(0, -1, 15, 30, 60)
                val curIdx = modes.indexOf(sleepMode).coerceAtLeast(0)
                val nextMode = modes[(curIdx + delta + modes.size) % modes.size]
                applySleepModeQuick(nextMode)
            }
            binding.btnQuickDmSize.id -> {
                val sizes = floatArrayOf(18f, 20f, 24f, 28f)
                val curIdx = sizes.indices.minByOrNull { kotlin.math.abs(sizes[it] - authStorage.danmakuTextSizeSp) } ?: 1
                authStorage.danmakuTextSizeSp = sizes[(curIdx + delta + sizes.size) % sizes.size]
                applyDanmakuStyleFromPrefs()
            }
            binding.btnQuickDmAlpha.id -> {
                val alphas = floatArrayOf(0.45f, 0.65f, 0.85f, 1.0f)
                val curIdx = alphas.indices.minByOrNull { kotlin.math.abs(alphas[it] - authStorage.danmakuAlpha) } ?: 2
                authStorage.danmakuAlpha = alphas[(curIdx + delta + alphas.size) % alphas.size]
                applyDanmakuStyleFromPrefs()
            }
            binding.btnQuickDmArea.id -> {
                val areas = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f)
                val curIdx = areas.indices.minByOrNull { kotlin.math.abs(areas[it] - authStorage.danmakuAreaRatio) } ?: 1
                authStorage.danmakuAreaRatio = areas[(curIdx + delta + areas.size) % areas.size]
                applyDanmakuStyleFromPrefs()
            }
            else -> return false
        }
        updateMenuLabels()
        return true
    }

    internal fun applySleepModeQuick(nextMode: Int) {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepMode = nextMode
        when {
            nextMode == 0 -> {
                sleepEndRealtimeMs = 0L
                applyPlayEndMode()
                showNotice("已关闭睡眠定时")
            }
            nextMode == -1 -> {
                sleepEndRealtimeMs = 0L
                applyPlayEndMode()
                showNotice("将在本集播完后自动退出")
            }
            else -> {
                sleepEndRealtimeMs = android.os.SystemClock.elapsedRealtime() + nextMode * 60_000L
                sleepTimerJob = lifecycleScope.launch {
                    delay(nextMode * 60_000L)
                    if (isFinishing || isDestroyed) return@launch
                    sleepMode = 0
                    reportFinalProgress()
                    player?.pause()
                    binding.root.keepScreenOn = false
                    TvToast.show(this@PlayerActivity, "睡眠定时已到，已暂停并退出")
                    finish()
                }
                showNotice("已设 $nextMode 分钟后自动关闭")
            }
        }
    }

    internal fun initPlayer() {
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        // Balanced 4K buffer: smooth 2x-4x playback without eating 400MB+ RAM on TV boxes
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,   // minBufferMs
                45_000,   // maxBufferMs
                750,      // bufferForPlaybackMs (faster first-frame startup & episode switching)
                2_000     // bufferForPlaybackAfterRebufferMs
            )
            .build()
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
                // Snap seek to nearest keyframe within 2.5s so 4K/8K HW decoders don't decode full GOPs
                setSeekParameters(SeekParameters(2_500_000L, 2_500_000L))
            }
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                binding.root.removeCallbacks(bufferingWatchdogRunnable)
                if (playbackState == Player.STATE_BUFFERING) {
                    if (player?.playWhenReady == true) {
                        binding.root.postDelayed(bufferingWatchdogRunnable, bufferingTimeoutMs)
                    }
                    if (binding.layoutPlayerLoading.visibility != View.VISIBLE && !isAudioOnlyMode) {
                        binding.pbMidBuffering.visibility = View.VISIBLE
                    }
                    return
                }
                binding.pbMidBuffering.visibility = View.GONE
                if (playbackState == Player.STATE_READY) {
                    if (perfLoggedReadyForGen != partSessionGen && loadPartStartedAtMs > 0L) {
                        perfLoggedReadyForGen = partSessionGen
                        val readyMs = SystemClock.elapsedRealtime() - loadPartStartedAtMs
                        Log.i("BTV_PERF", "play_ready_ms=$readyMs bvid=$bvid qn=$currentQn")
                    }
                    if (seekPerfStartMs > 0L) {
                        val seekMs = SystemClock.elapsedRealtime() - seekPerfStartMs
                        seekPerfStartMs = 0L
                        Log.i("BTV_PERF", "seek_ready_ms=$seekMs target_sec=$seekPerfTargetSec bvid=$bvid")
                    }
                    binding.layoutPlayerLoading.visibility = View.GONE
                    hideChannelBackdrop()
                    hideTopHudDelayed()
                    if (currentPartIndex + 1 < cids.size && prefetchNextJob == null) {
                        scheduleNextStreamPrefetch(delayMs = 3_000L)
                    }
                    maybeRefreshHeatmapCurve()
                    startHeatmapBackfillIfNeeded()
                    if (pendingCloudResumeMs > 0L) {
                        val targetMs = pendingCloudResumeMs
                        pendingCloudResumeMs = 0L
                        applyCloudResumeNow(targetMs)
                    } else if (pendingSkipIntroSec > 0) {
                        val skipSec = pendingSkipIntroSec
                        pendingSkipIntroSec = 0
                        val durMs = player?.duration ?: 0L
                        if (durMs > (skipSec + 20) * 1000L) {
                            player?.seekTo(skipSec * 1000L)
                            binding.danmakuView.onSeekTo(skipSec.toDouble())
                            showNotice("已自动跳过片头 ${skipSec}s")
                        }
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    handlePlaybackEnded()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.root.keepScreenOn = isPlaying
                if (isPlaying) {
                    hasRefreshedExpiredStream = false
                    if (boostLevelIndex > 0) applyLoudnessBoost()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                binding.root.removeCallbacks(bufferingWatchdogRunnable)
                binding.layoutPlayerLoading.visibility = View.GONE
                val info = currentStreamInfo
                val shouldAutoPlay = (player?.playWhenReady == true) &&
                    lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                CrashLogger.logError("PLAYER", "Error bvid=$bvid qn=$currentQn cdn=$cdnIndex playing=$shouldAutoPlay: ${error.errorCodeName}", error)
                val isDecodeError = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                val isAudioError = error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED
                if (isDecodeError && info != null) {
                    val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                    failedCodecIdsForCurrent.add(info.codecId)
                    decodeFallbackCount += 1
                    if (decodeFallbackCount == 1) {
                        binding.layoutPlayerLoading.visibility = View.VISIBLE
                        binding.tvPlayerStatus.text = "硬解异常，正在切换备用编码…"
                        if (shouldAutoPlay) showNotice("当前编码硬解异常，已自动切换备用编码（AV1 / H.264）")
                        loadPart(currentPartIndex, resumeSec = posSec, keepDecodeFallback = true, autoPlay = shouldAutoPlay)
                        return
                    } else if (decodeFallbackCount == 2) {
                        val lowerQn = info.availableQns.firstOrNull { it < currentQn } ?: if (currentQn > 80) 80 else 0
                        if (lowerQn > 0 && lowerQn < currentQn) {
                            currentQn = lowerQn
                            binding.layoutPlayerLoading.visibility = View.VISIBLE
                            binding.tvPlayerStatus.text = "正在降级至 ${AuthStorage.qnToLabel(lowerQn)} 续播…"
                            if (shouldAutoPlay) showNotice("高规格硬解异常，已自动切换 ${AuthStorage.qnToLabel(lowerQn)}")
                            loadPart(currentPartIndex, resumeSec = posSec, keepDecodeFallback = true, autoPlay = shouldAutoPlay)
                            return
                        }
                    }
                    if (shouldAutoPlay) TvToast.show(this@PlayerActivity, "视频硬解异常，请按菜单键切换清晰度或编码", 3200L)
                    return
                }
                if (isAudioError && info != null && !usingFallbackAudio && info.fallbackAudioUrls.isNotEmpty()) {
                    usingFallbackAudio = true
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在切换标准 AAC 音轨…"
                    if (shouldAutoPlay) showNotice("当前音轨不兼容，已自动切换标准 AAC")
                    startExoPlayback(info, ((player?.currentPosition ?: 0L) / 1000L).toInt(), autoPlay = shouldAutoPlay)
                } else if (info != null && cdnIndex + 1 < info.videoUrls.size) {
                    cdnIndex += 1
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在切换备用线路 ${cdnIndex + 1}…"
                    if (shouldAutoPlay) showNotice("当前线路异常，自动切换备用 CDN 线路 ${cdnIndex + 1}")
                    startExoPlayback(info, ((player?.currentPosition ?: 0L) / 1000L).toInt(), autoPlay = shouldAutoPlay)
                } else if (!hasRefreshedExpiredStream) {
                    hasRefreshedExpiredStream = true
                    val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在刷新视频流地址…"
                    if (shouldAutoPlay) showNotice("流地址可能已过期，正在自动刷新续播…")
                    loadPart(currentPartIndex, resumeSec = posSec, autoPlay = shouldAutoPlay)
                } else {
                    if (shouldAutoPlay) TvToast.show(this@PlayerActivity, "播放出错: ${error.message}", 3200L)
                }
            }
        })
        player = exo
        binding.playerView.player = exo
        startMainLoop()
        startHeartbeatLoop()
    }

    internal fun handlePlaybackEnded() {
        hideUpNextOverlay()
        val endDurMs = player?.duration?.coerceAtLeast(0L) ?: 0L
        com.bililitetv.util.WatchProgressStore.record(bvid, endDurMs, endDurMs, forceFinished = true)
        when (
            com.bililitetv.ui.player.PlayerEndPolicy.resolve(
                sleepMode = sleepMode,
                upNextDismissed = upNextDismissedForCurrent,
                isTvChannelMode = isTvChannelMode,
                playEndMode = authStorage.playEndMode,
                hasNextPart = currentPartIndex + 1 < cids.size
            )
        ) {
            com.bililitetv.ui.player.PlayerEndAction.SLEEP_EXIT -> {
                sleepMode = 0
                reportFinalProgress()
                binding.root.keepScreenOn = false
                TvToast.show(this, "本集已播完，已按定时关闭退出")
                finish()
            }
            com.bililitetv.ui.player.PlayerEndAction.DISMISSED_STAY,
            com.bililitetv.ui.player.PlayerEndAction.NONE -> Unit
            com.bililitetv.ui.player.PlayerEndAction.PAUSE_AT_END -> {
                showCustomController()
                binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        binding.layoutCustomController.removeCallbacks(commitSeekRunnable)
                showNotice("本集已播完（已设为播完暂停）")
            }
            com.bililitetv.ui.player.PlayerEndAction.NEXT_PART -> {
                currentPartIndex += 1
                val nextTitle = partTitles.getOrNull(currentPartIndex).orEmpty()
                if (bvids.isNotEmpty() && nextTitle.isNotBlank()) {
                    binding.tvPlayerTitle.text = nextTitle
                }
                showNotice("自动连播：${nextTitle.ifBlank { "下一 P" }.take(22)}")
                loadPart(currentPartIndex, resumeSec = 0)
            }
            com.bililitetv.ui.player.PlayerEndAction.ZAP_CHANNEL -> zapChannel(+1)
            com.bililitetv.ui.player.PlayerEndAction.AUTO_RELATED -> {
                val cachedNext = relatedVideos.firstOrNull()
                if (cachedNext != null) {
                    showNotice("自动连播相关推荐：${cachedNext.title}")
                    switchToVideoInPlace(cachedNext)
                    return
                }
                val endGen = partSessionGen
                val curBvid = bvid
                lifecycleScope.launch {
                    val related = runCatching { biliApi.fetchRelatedVideos(curBvid) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(emptyList())
                    if (endGen != partSessionGen || isFinishing || isDestroyed) return@launch
                    val next = related.firstOrNull() ?: return@launch
                    showNotice("自动连播相关推荐：${next.title}")
                    switchToVideoInPlace(next)
                }
            }
        }
    }

    internal fun loadPart(partIdx: Int, resumeSec: Int, keepDecodeFallback: Boolean = false, autoPlay: Boolean = true) {
        if (!keepDecodeFallback) {
            failedCodecIdsForCurrent.clear()
            decodeFallbackCount = 0
        }
        binding.layoutPlayerLoading.visibility = View.VISIBLE
        binding.pbPlayerLoading.visibility = View.VISIBLE
        binding.tvPlayerStatus.text = "正在解析 4K/HDR 视频流…"
        partSessionGen += 1L
        val sessionGen = partSessionGen
        loadPartJob?.cancel()
        metaLoadJob?.cancel()
        onlineLoadJob?.cancel()
        videoshotLoadJob?.cancel()
        sponsorLoadJob?.cancel()
        relatedLoadJob?.cancel()
        upVideosLoadJob?.cancel()
        interactModalJob?.cancel()
        danmakuCoordinator.reset(sessionGen)
        latestDanmakuItems = emptyList()
        binding.danmakuView.setDanmakuList(emptyList())
        heatmapComputeJob?.cancel()
        heatmapComputeJob = null
        heatmapBackfillJob?.cancel()
        heatmapBackfillJob = null
        heatmapBackfillStartedForGen = -1L
        heatmapRawSegments.clear()
        heatmapDataVersion = 0L
        heatmapRenderedVersion = -1L
        heatmapRenderedDurSec = 0.0
        binding.pbCtrlProgress.setHeatmapCurve(FloatArray(0))
        commentsLoadJob?.cancel()
        skippedSegmentKeys.clear()
        lastSponsorUndoMs = -1L
        lastSponsorUndoExpireAt = 0L
        resumeRestartExpireAt = 0L
        stopTempFastForward(restoreSpeed = false)
        prefetchNextJob?.cancel()
        prefetchNextJob = null
        cdnIndex = 0
        usingFallbackAudio = false
        videoshotPreviewer.reset(null)
        subtitleManager.reset(emptyList())
        chapters = emptyList()
        upNextDismissedForCurrent = false
        lastUpNextSecShown = -1
        hideUpNextOverlay()
        binding.pbCtrlProgress.setChapterFractions(emptyList())
        binding.pbCtrlProgress.setSkipSegments(emptyList(), 0.0)
        clearAbLoop(silent = true)
        binding.tvCtrlChapter.visibility = View.GONE
        loadPartStartedAtMs = SystemClock.elapsedRealtime()
        val resolvedPartBvid = bvids.getOrNull(partIdx)?.takeIf { it.isNotBlank() } ?: bvid
        bvid = resolvedPartBvid
        aids.getOrNull(partIdx)?.takeIf { it > 0L }?.let { aid = it }
        onlineWatchingText = ""
        cancelScrubbing()
        pendingCloudResumeMs = 0L
        binding.tvSubtitle.visibility = View.GONE
        setCommentSidebarVisible(false)
        sidebarCommentCursor = 0
        sidebarCommentsEnd = false
        sidebarCommentsLoading = false
        sidebarCommentAdapter.submit(emptyList())
        sponsorSegments = emptyList()

        loadPartJob = lifecycleScope.launch {
            var resolvedCid = 0L
            var usedPrefetch = false
            runCatching {
                val partBvid = bvids.getOrNull(partIdx)?.takeIf { it.isNotBlank() } ?: bvid
                bvid = partBvid
                aids.getOrNull(partIdx)?.takeIf { it > 0L }?.let { aid = it }
                val epId = epIds.getOrNull(partIdx) ?: 0L

                var cid = cids.getOrNull(partIdx) ?: 0L
                val bvidCached = if (cid <= 0L && failedCodecIdsForCurrent.isEmpty()) {
                    com.bililitetv.util.StreamPrefetchCache.takeByBvid(bvid, currentQn)
                } else null
                if (bvidCached != null) {
                    cid = bvidCached.cid
                    resolvedCid = cid
                    usedPrefetch = true
                    bvidCached.info
                } else {
                    if (cid <= 0L) {
                        val d = biliApi.fetchVideoDetail(bvid)
                        aid = d.aid
                        upMid = d.upMid
                        if (binding.tvPlayerTitle.text.isNullOrBlank()) binding.tvPlayerTitle.text = d.title
                        if (currentCoverUrl.isBlank() && d.coverUrl.isNotBlank()) currentCoverUrl = d.coverUrl
                        if (authorName.isBlank()) authorName = d.author
                        if (d.pubDateSec > 0L) pubDateSec = d.pubDateSec
                        if (d.pages.size > 1) {
                            cids = d.pages.map { it.cid }.toLongArray()
                            partTitles = d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
                            partCovers = emptyArray()
                            cid = cids.getOrNull(partIdx) ?: d.cid
                        } else if (d.seasonEpisodes.size > 1 && !isTvChannelMode) {
                            bvids = d.seasonEpisodes.map { it.bvid }.toTypedArray()
                            aids = d.seasonEpisodes.map { it.aid }.toLongArray()
                            cids = d.seasonEpisodes.map { it.cid }.toLongArray()
                            partTitles = d.seasonEpisodes.mapIndexed { i, ep -> "${i + 1}. ${ep.title}" }.toTypedArray()
                            partCovers = d.seasonEpisodes.map { it.coverUrl }.toTypedArray()
                            currentPartIndex = bvids.indexOf(bvid).coerceAtLeast(0)
                            cid = cids.getOrNull(currentPartIndex) ?: d.cid
                        } else {
                            cids = d.pages.map { it.cid }.toLongArray()
                            partTitles = d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
                            cid = cids.getOrNull(partIdx) ?: d.cid
                        }
                    }
                    resolvedCid = cid
                    // Critical path first: resolve play stream exclusively before launching secondary requests.
                    val prefetchKey = "$bvid:$cid:$currentQn"
                    val cachedPrefetch = takePrefetchedStream(prefetchKey)
                    when {
                        cachedPrefetch != null && failedCodecIdsForCurrent.isEmpty() -> {
                            usedPrefetch = true
                            cachedPrefetch
                        }
                    isTvChannelMode && currentQn == authStorage.preferredQn && failedCodecIdsForCurrent.isEmpty() -> {
                        val tvCached = BiliApp.tvChannelFeed.takePrefetchedStream(bvid)
                        if (tvCached != null) {
                            usedPrefetch = true
                            tvCached
                        } else {
                            biliApi.fetchPlayStream(bvid, cid, currentQn, epId = epId, excludeCodecIds = failedCodecIdsForCurrent.toSet())
                        }
                    }
                        else -> biliApi.fetchPlayStream(bvid, cid, currentQn, epId = epId, excludeCodecIds = failedCodecIdsForCurrent.toSet())
                    }
                }
            }.onSuccess { streamInfo ->
                if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@onSuccess
                val resolveMs = SystemClock.elapsedRealtime() - loadPartStartedAtMs
                Log.i("BTV_PERF", "play_resolve_ms=$resolveMs bvid=$bvid qn=${streamInfo.actualQn} cached=$usedPrefetch")
                currentStreamInfo = streamInfo
                activeAudioTrackIndex = streamInfo.activeAudioIndex
                currentQn = streamInfo.actualQn
                currentQualityLabel = streamInfo.qualityLabel
                if (streamInfo.availableQns.isNotEmpty()) availableQns = streamInfo.availableQns
                updateMenuLabels()
                startExoPlayback(streamInfo, resumeSec, autoPlay = autoPlay)
                // Launch non-first-frame metadata, danmaku, videoshot, and related shelf after ExoPlayer starts buffering.
                launchPostPlaybackExtras(sessionGen, bvid, resolvedCid, resumeSec)
                if (isTvChannelMode) {
                    lifecycleScope.launch { BiliApp.tvChannelFeed.ensureBufferAndPrefetch(biliApi, currentQn) }
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@onFailure
                CrashLogger.logError("PLAYURL", "Resolve failed bvid=$bvid qn=$currentQn", err)
                binding.pbPlayerLoading.visibility = View.GONE
                binding.tvPlayerStatus.text = "解析失败: ${err.message}"
                if (!isFinishing && !isDestroyed) {
                    TvDarkModal.showMessage(
                        context = this@PlayerActivity,
                        title = "视频流解析失败",
                        message = err.message ?: "网络波动，是否重新解析？",
                        positiveLabel = "重新加载"
                    ) {
                        loadPart(partIdx, resumeSec)
                    }
                }
            }
        }
    }

    internal fun ensureDanmakuSegmentLoaded(cid: Long, segIndex: Int) {
        val sessionGen = partSessionGen
        danmakuCoordinator.ensureSegmentLoaded(
            sessionGen = sessionGen,
            aid = aid,
            cid = cid,
            segIndex = segIndex,
            localKeywords = authStorage.getBlockedKeywordList(),
            cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudDanmakuFilters else emptyList(),
            blockColorful = authStorage.danmakuBlockColorful,
            mergeRepeats = authStorage.danmakuMergeRepeat,
            currentPosSecProvider = { (player?.currentPosition ?: 0L) / 1000.0 },
            onRawSegmentTimestamps = { seg, rawTs ->
                recordHeatmapSegment(sessionGen, seg, rawTs)
            }
        ) { mergedSorted, isFirstSegment, posSec ->
            latestDanmakuItems = mergedSorted
            if (isFirstSegment) {
                binding.danmakuView.setDanmakuList(mergedSorted)
                if (posSec > 1.0) binding.danmakuView.onSeekTo(posSec)
            } else {
                binding.danmakuView.updateDanmakuListKeepActive(mergedSorted, posSec)
            }
            maybeRefreshHeatmapCurve()
        }
    }

    internal fun recordHeatmapSegment(sessionGen: Long, segIndex: Int, rawTimestamps: FloatArray) {
        if (sessionGen != partSessionGen || rawTimestamps.isEmpty()) return
        heatmapRawSegments[segIndex] = rawTimestamps
        heatmapDataVersion += 1L
        maybeRefreshHeatmapCurve()
    }

    internal fun startHeatmapBackfillIfNeeded() {
        val sessionGen = partSessionGen
        if (heatmapBackfillStartedForGen == sessionGen) return
        val durSec = (player?.duration ?: 0L) / 1000.0
        val cid = cids.getOrNull(currentPartIndex) ?: 0L
        if (durSec <= 360.0 || cid <= 0L) return
        val totalSegs = kotlin.math.ceil(durSec / 360.0).toInt()
        if (totalSegs <= 1) return

        heatmapBackfillStartedForGen = sessionGen
        val targetAid = aid
        heatmapBackfillJob?.cancel()
        heatmapBackfillJob = lifecycleScope.launch {
            delay(1_500L)
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            val missingSegs = com.bililitetv.util.DanmakuHeatmap.selectBackfillSegments(
                totalSegments = totalSegs,
                loadedSegments = heatmapRawSegments.keys.toSet()
            )
            for (seg in missingSegs) {
                if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
                if (heatmapRawSegments.containsKey(seg)) continue
                val rawSeg = runCatching { biliApi.fetchSegmentedDanmaku(targetAid, cid, seg) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrNull()
                if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
                if (!rawSeg.isNullOrEmpty()) {
                    val ts = FloatArray(rawSeg.size) { idx -> rawSeg[idx].timeSec.toFloat() }
                    recordHeatmapSegment(sessionGen, seg, ts)
                }
                delay(120L)
            }
        }
    }

    internal fun maybeRefreshHeatmapCurve() {
        val durSec = (player?.duration ?: 0L) / 1000.0
        if (durSec < 10.0) return
        val segSnapshots = if (heatmapRawSegments.isNotEmpty()) {
            heatmapRawSegments.values.toList()
        } else {
            emptyList()
        }
        val fallbackItems = if (segSnapshots.isEmpty()) latestDanmakuItems else emptyList()
        if (segSnapshots.isEmpty() && fallbackItems.size < 8) return

        val dataVer = if (segSnapshots.isNotEmpty()) heatmapDataVersion else fallbackItems.size.toLong()
        if (dataVer == heatmapRenderedVersion && kotlin.math.abs(durSec - heatmapRenderedDurSec) < 2.0) return
        heatmapRenderedVersion = dataVer
        heatmapRenderedDurSec = durSec
        val sessionGen = partSessionGen
        heatmapComputeJob?.cancel()
        heatmapComputeJob = lifecycleScope.launch {
            val curve = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                if (segSnapshots.isNotEmpty()) {
                    com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurveFromSegments(segSnapshots, durSec)
                } else {
                    com.bililitetv.util.DanmakuHeatmap.computeNormalizedCurve(fallbackItems, durSec)
                }
            }
            if (sessionGen == partSessionGen && !isFinishing && !isDestroyed) {
                binding.pbCtrlProgress.setHeatmapCurve(curve)
            }
        }
    }

    private fun launchPostPlaybackExtras(sessionGen: Long, partBvid: String, cid: Long, resumeSec: Int) {
        if (sessionGen != partSessionGen || isFinishing || isDestroyed) return
        ensureDanmakuSegmentLoaded(cid, (resumeSec / 360) + 1)
        metaLoadJob = lifecycleScope.launch {
            val meta = runCatching { biliApi.fetchPlayerMeta(partBvid, cid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull() ?: return@launch
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            chapters = meta.chapters
            subtitleManager.reset(meta.subtitles)
            val preferredSub = subtitleManager.pickPreferredTrack(
                mode = authStorage.subtitleAutoMode,
                videoTitle = binding.tvPlayerTitle.text?.toString().orEmpty()
            )
            if (preferredSub != null) {
                runCatching { subtitleManager.selectTrack(preferredSub) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            if (resumeSec <= 3 && !isTvChannelMode && meta.lastPlayTimeMs > 5000L &&
                (meta.lastPlayCid == 0L || meta.lastPlayCid == cid)
            ) {
                val exo = player
                if (exo != null && exo.playbackState == Player.STATE_READY) {
                    applyCloudResumeNow(meta.lastPlayTimeMs)
                } else {
                    pendingCloudResumeMs = meta.lastPlayTimeMs
                }
            }
            updateMenuLabels()
        }
        if (authStorage.sponsorBlockEnabled) {
            sponsorLoadJob = lifecycleScope.launch {
                val segs = runCatching { sponsorBlockApi.fetchSkipSegments(partBvid) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrDefault(emptyList())
                if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
                sponsorSegments = segs
                val durSec = ((player?.duration ?: 0L) / 1000.0)
                if (durSec > 1.0) binding.pbCtrlProgress.setSkipSegments(sponsorSegments, durSec)
            }
        }
        videoshotLoadJob = lifecycleScope.launch {
            val shot = runCatching { biliApi.fetchVideoshot(partBvid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull()
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            videoshotPreviewer.reset(shot)
        }
        onlineLoadJob = lifecycleScope.launch {
            val text = runCatching { biliApi.fetchOnlineTotal(partBvid, cid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault("")
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            onlineWatchingText = text
            updateMenuLabels()
        }
        relatedLoadJob = lifecycleScope.launch {
            val rel = runCatching { biliApi.fetchRelatedVideos(partBvid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(emptyList())
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
            playerRelatedSeenBvids.clear()
            playerRelatedSeenBvids.add(partBvid)
            playerRelatedHasMore = true
            isLoadingMorePlayerRelated = false
            relatedVideos = rel.filter { playerRelatedSeenBvids.add(it.bvid) }
            updateMenuLabels()
            if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 0) {
                refreshRelatedShelfContent()
            }
            if (!isTvChannelMode && currentPartIndex + 1 >= cids.size && relatedVideos.isNotEmpty() && prefetchNextJob == null) {
                scheduleNextStreamPrefetch(delayMs = 3_500L)
            }
        }
        if (upMid <= 0L || (cids.size <= 1 && !isTvChannelMode)) {
            lifecycleScope.launch {
                runCatching { biliApi.fetchVideoDetail(partBvid) }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                }.onSuccess { d ->
                    if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@onSuccess
                    if (upMid <= 0L) upMid = d.upMid
                    if (aid <= 0L) aid = d.aid
                    if (currentCoverUrl.isBlank() && d.coverUrl.isNotBlank()) currentCoverUrl = d.coverUrl
                    if (authorName.isBlank()) authorName = d.author
                    if (d.pubDateSec > 0L) {
                        pubDateSec = d.pubDateSec
                        updateMenuLabels()
                    }
                    if (cids.size <= 1 && !isTvChannelMode && d.seasonEpisodes.size > 1) {
                        bvids = d.seasonEpisodes.map { it.bvid }.toTypedArray()
                        aids = d.seasonEpisodes.map { it.aid }.toLongArray()
                        cids = d.seasonEpisodes.map { it.cid }.toLongArray()
                        partTitles = d.seasonEpisodes.mapIndexed { i, ep -> "${i + 1}. ${ep.title}" }.toTypedArray()
                        partCovers = d.seasonEpisodes.map { it.coverUrl }.toTypedArray()
                        currentPartIndex = bvids.indexOf(bvid).coerceAtLeast(0)
                    }
                    updateMenuLabels()
                    if (binding.layoutRelatedShelf.visibility == View.VISIBLE) {
                        binding.btnShelfTabEpisodes.visibility = if (cids.size > 1) View.VISIBLE else View.GONE
                        binding.btnShelfTabUpVideos.visibility = if (upMid > 0L) View.VISIBLE else View.GONE
                        if (shelfTabMode == 1) refreshRelatedShelfContent()
                    }
                }
            }
        }
    }

    internal fun startExoPlayback(streamInfo: PlayStreamInfo, resumeSec: Int, resumeMsOverride: Long = -1L, autoPlay: Boolean = true) {
        val exo = player ?: return
        val dataSourceFactory = BiliApp.httpClient.createMediaDataSourceFactory(BiliHttpClient.REFERER)

        val videoUrl = streamInfo.videoUrls.getOrElse(cdnIndex) { streamInfo.videoUrls.firstOrNull().orEmpty() }
        if (videoUrl.isBlank()) {
            binding.layoutPlayerLoading.visibility = View.GONE
            showNotice("未获取到有效视频流地址")
            return
        }
        val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(videoUrl))

        val selectedTrackUrls = streamInfo.audioTracks.getOrNull(activeAudioTrackIndex)?.urls
        val activeAudioList = when {
            usingFallbackAudio && streamInfo.fallbackAudioUrls.isNotEmpty() -> streamInfo.fallbackAudioUrls
            !selectedTrackUrls.isNullOrEmpty() -> selectedTrackUrls
            else -> streamInfo.audioUrls
        }
        val audioUrl = activeAudioList.getOrElse(cdnIndex) { activeAudioList.firstOrNull().orEmpty() }
        if (streamInfo.isDash && audioUrl.isNotBlank()) {
            val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(audioUrl))
            exo.setMediaSource(MergingMediaSource(true, videoSource, audioSource))
        } else {
            exo.setMediaSource(videoSource)
        }

        exo.prepare()
        pendingSkipIntroSec = 0
        if (resumeMsOverride >= 0L) {
            pendingCloudResumeMs = 0L
            if (resumeMsOverride > 0L) exo.seekTo(resumeMsOverride)
        } else if (resumeSec > 3) {
            pendingCloudResumeMs = 0L
            exo.seekTo(resumeSec * 1000L)
            resumeRestartExpireAt = System.currentTimeMillis() + 6500L
            showNotice("已续播至 ${formatMs(resumeSec * 1000L)}（按上键从头播放）")
        } else if (!isTvChannelMode && authStorage.skipIntroSec > 0) {
            pendingSkipIntroSec = authStorage.skipIntroSec
        }
        applyPlaybackSpeed(speedSteps[speedIndex])
        val (playNow, deferToOnStart) = resolveAutoPlayStart(
            autoPlay = autoPlay,
            isStarted = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        )
        if (deferToOnStart) wasPlayingBeforeStop = true
        if (playNow) fadeInPlayerAudio()
        exo.playWhenReady = playNow
    }

    internal fun startMainLoop() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            var lastUiTickMs = 0L
            while (isActive) {
                val exo = player
                val needsHighRate = exo != null && exo.isPlaying && binding.danmakuView.isDanmakuVisible
                delay(if (needsHighRate) 80L else 180L)
                if (exo == null) continue

                if (abLoopStartMs >= 0L && abLoopEndMs > abLoopStartMs && exo.isPlaying && exo.currentPosition >= abLoopEndMs) {
                    exo.seekTo(abLoopStartMs)
                    binding.danmakuView.onSeekTo(abLoopStartMs / 1000.0)
                }
                val posSec = exo.currentPosition / 1000.0
                if (binding.danmakuView.isDanmakuVisible) {
                    binding.danmakuView.updatePlayback(posSec, exo.isPlaying)
                }

                val nowMs = System.currentTimeMillis()
                val durMsLoop = exo.duration
                val posMsLoop = exo.currentPosition
                if (durMsLoop > 20_000L && prefetchNextJob == null &&
                    (posMsLoop >= (durMsLoop * 0.65).toLong() || durMsLoop - posMsLoop <= 45_000L)
                ) {
                    scheduleNextStreamPrefetch()
                }
                if (nowMs - lastUiTickMs >= 180L) {
                    lastUiTickMs = nowMs
                    if (isCustomControllerVisible()) {
                        updateCustomControllerProgress()
                    } else if (authStorage.miniProgressBarEnabled &&
                        binding.layoutRelatedShelf.visibility != View.VISIBLE &&
                        binding.layoutQuickMenu.visibility != View.VISIBLE &&
                        !isAudioOnlyMode
                    ) {
                        val dur = exo.duration.coerceAtLeast(0L)
                        if (dur > 0L) {
                            binding.pbMiniProgress.progress = ((exo.currentPosition.coerceAtLeast(0L) * 1000L) / dur).toInt().coerceIn(0, 1000)
                            binding.pbMiniProgress.secondaryProgress = ((exo.bufferedPosition.coerceAtLeast(0L) * 1000L) / dur).toInt().coerceIn(0, 1000)
                            if (binding.pbMiniProgress.visibility != View.VISIBLE) binding.pbMiniProgress.visibility = View.VISIBLE
                        }
                    } else if (binding.pbMiniProgress.visibility == View.VISIBLE) {
                        binding.pbMiniProgress.visibility = View.GONE
                    }
                    updateUpNextCountdown(exo)
                    val cue = subtitleManager.cueAt(posSec)
                    if (cue != null && !isAudioOnlyMode) {
                        if (binding.tvSubtitle.text != cue) binding.tvSubtitle.text = cue
                        if (binding.tvSubtitle.visibility != View.VISIBLE) binding.tvSubtitle.visibility = View.VISIBLE
                    } else if (binding.tvSubtitle.visibility == View.VISIBLE) {
                        binding.tvSubtitle.visibility = View.GONE
                    }
                    if (showStatsOverlay && nowMs - lastStatsUpdateMs >= 1000L) {
                        lastStatsUpdateMs = nowMs
                        val totalCdn = currentStreamInfo?.videoUrls?.size ?: 1
                        binding.tvStatsOverlay.text = PlayerStatsFormatter.format(
                            exo, currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) },
                            cdnIndex, totalCdn, onlineWatchingText,
                            danmakuFps = if (binding.danmakuView.isDanmakuVisible) binding.danmakuView.currentFps else -1,
                            danmakuCount = binding.danmakuView.activeCount
                        )
                    }

                    // Dynamically pre-load next 6-minute Protobuf danmaku segment
                    val cid = cids.getOrNull(currentPartIndex) ?: 0L
                    val segIdx = (posSec.toInt() / 360) + 1
                    if (cid > 0L && !danmakuCoordinator.isSegmentLoaded(segIdx)) {
                        ensureDanmakuSegmentLoaded(cid, segIdx)
                    }
                    val nextSegIdx = danmakuLookaheadSegment(posSec, durMsLoop / 1000.0)
                    if (cid > 0L && nextSegIdx != null && !danmakuCoordinator.isSegmentLoaded(nextSegIdx)) {
                        ensureDanmakuSegmentLoaded(cid, nextSegIdx)
                    }

                    if (authStorage.sponsorBlockEnabled && exo.isPlaying && sponsorSegments.isNotEmpty()) {
                        for (seg in sponsorSegments) {
                            if (posSec >= seg.startSec && posSec < seg.endSec - 0.5) {
                                val key = "${seg.startSec}-${seg.endSec}"
                                if (skippedSegmentKeys.add(key)) {
                                    lastSponsorUndoMs = (seg.startSec * 1000.0).toLong().coerceAtLeast(0L)
                                    lastSponsorUndoExpireAt = System.currentTimeMillis() + 8_000L
                                    exo.seekTo((seg.endSec * 1000.0).toLong())
                                    binding.danmakuView.onSeekTo(seg.endSec)
                                    showNotice("空降助手 · 已跳过 ${categoryToZh(seg.category)}（按上键撤销）")
                                }
                                break
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        sleepTimerJob?.cancel()
        heartbeatJob = lifecycleScope.launch {
            while (isActive) {
                delay(15_000L)
                val exo = player ?: continue
                val cid = cids.getOrNull(currentPartIndex) ?: continue
                if (exo.isPlaying && aid > 0L && cid > 0L) {
                    biliApi.reportHeartbeat(aid, cid, exo.currentPosition / 1000L)
                }
            }
        }
    }

    internal fun cycleSpeed() {
        val current = speedSteps[speedIndex]
        val presetIdx = quickSpeedPresets.indexOfFirst { it > current + 0.01f }
        val nextSpeed = if (presetIdx >= 0) quickSpeedPresets[presetIdx] else quickSpeedPresets.first()
        speedIndex = speedSteps.indexOfFirst { kotlin.math.abs(it - nextSpeed) < 0.01f }.coerceAtLeast(0)
        applyPlaybackSpeed(nextSpeed)
        updateMenuLabels()
        showNotice("播放倍速: ${nextSpeed}x")
    }

    internal fun updateMenuLabels() {
        val rawPartLabel = partTitles.getOrNull(currentPartIndex).orEmpty().trim()
        val mainTitle = binding.tvPlayerTitle.text?.toString().orEmpty().trim()
        val strippedPart = rawPartLabel.replace(Regex("^P\\d+\\s+"), "").trim()
        val shouldShowPart = rawPartLabel.isNotBlank() && (
            cids.size > 1 || (
                strippedPart.isNotBlank() &&
                strippedPart != mainTitle &&
                !mainTitle.startsWith(strippedPart.take(12)) &&
                !strippedPart.startsWith(mainTitle.take(12))
            )
        )
        val parts = mutableListOf<String>()
        if (isTvChannelMode) parts.add("随心看 #${BiliApp.tvChannelFeed.channelNumber()}")
        if (authorName.isNotBlank()) parts.add(authorName)
        if (pubDateSec > 0L) {
            parts.add("发布于 " + java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date(pubDateSec * 1000L)))
        }
        if (shouldShowPart) parts.add(rawPartLabel)
        binding.tvPlayerMeta.text = parts.joinToString("  ·  ")
        updatePlayerEndTime()

        val qLabel = currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) }

        // Top 2x2 high-frequency quick tiles
        val qShort = currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) }
            .replace("超清 ", "").replace("高清 ", "").replace("流畅 ", "").replace("大会员", "")
            .trim().let {
                when {
                    it.contains("杜比") -> "杜比"
                    it.contains("HDR") -> "HDR"
                    it.contains("8K") -> "8K"
                    it.contains("4K") -> "4K"
                    it.contains("1080P60") || it.contains("60帧") -> "1080P60"
                    it.contains("1080") -> "1080P"
                    it.contains("720") -> "720P"
                    else -> it.take(6).ifBlank { "自动" }
                }
            }
        binding.tvQuickQualityVal.text = "$qShort ›"
        binding.tvQuickSpeedVal.text = "‹ ${speedSteps[speedIndex]}× ›"
        binding.tvQuickDanmakuVal.text = if (authStorage.danmakuEnabled) "‹ 开 ›" else "‹ 关 ›"
        val activeSubNow = subtitleManager.activeTrack
        binding.tvQuickSubtitleVal.text = when {
            activeSubNow != null -> "${activeSubNow.langDoc.take(5)} ›"
            subtitleManager.tracks.isEmpty() -> "无"
            else -> "关 ›"
        }

        val shortResize = resizeModeLabel().replace("原始比例", "原始").replace("充满画面", "铺满").replace("拉伸填满", "拉伸")
        binding.tvQuickResizeVal.text = "‹ $shortResize ›"
        val boostText = when (boostLevelIndex) {
            1 -> "+6dB"
            2 -> "+12dB"
            else -> "关"
        }
        binding.tvQuickBoostVal.text = "‹ $boostText ›"
        val shortEnd = authStorage.playEndModeLabel().replace("自动连播", "连播").replace("单集循环", "循环").replace("播完暂停", "暂停")
        binding.tvQuickPlayEndVal.text = "‹ $shortEnd ›"
        val shortSleep = sleepTimerLabel().replace("关闭", "关").replace("播完本集后退出", "本集后").replace("播完本集", "本集后")
        binding.tvQuickSleepVal.text = "‹ $shortSleep ›"
        binding.tvQuickDmSizeVal.text = "‹ ${authStorage.danmakuTextSizeSp.toInt()}sp ›"
        binding.tvQuickDmAlphaVal.text = "‹ ${(authStorage.danmakuAlpha * 100).toInt()}% ›"
        binding.tvQuickDmAreaVal.text = "‹ ${(authStorage.danmakuAreaRatio * 100).toInt()}% ›"

        val tracks = currentStreamInfo?.audioTracks.orEmpty()
        if (tracks.size > 1) {
            val tName = tracks.getOrNull(activeAudioTrackIndex)?.label?.substringBefore(" ") ?: "默认"
            binding.tvQuickAudioTrackVal.text = "$tName ›"
            binding.btnPlayerAudioTrack.visibility = View.VISIBLE
        } else {
            binding.tvQuickAudioTrackVal.text = "默认"
            binding.btnPlayerAudioTrack.visibility = View.VISIBLE
        }
        binding.btnPlayerChapter.visibility = if (chapters.isNotEmpty()) View.VISIBLE else View.GONE
        if (chapters.isNotEmpty()) binding.tvQuickChapterVal.text = "${chapters.size} 节 ›"

        // Sync bottom progress-bar icon-first quick pills
        val shortQuality = when {
            qLabel.contains("杜比") -> "杜比"
            qLabel.contains("8K") -> "8K"
            qLabel.contains("4K") -> "4K"
            qLabel.contains("HDR") -> "HDR"
            qLabel.contains("1080P60") || qLabel.contains("60帧") -> "1080P60"
            qLabel.contains("1080") -> "1080P"
            qLabel.contains("720") -> "720P"
            else -> qLabel.take(6)
        }
        binding.btnCtrlQuality.text = shortQuality
        binding.btnCtrlSpeed.text = "${speedSteps[speedIndex]}×"
        val hasQueue = cids.size > 1 || relatedVideos.isNotEmpty()
        binding.btnCtrlEpisodes.visibility = if (hasQueue) View.VISIBLE else View.GONE
        binding.btnCtrlEpisodes.text = when {
            cids.size > 1 -> "${currentPartIndex + 1}/${cids.size}"
            relatedVideos.isNotEmpty() -> "待播"
            else -> ""
        }
        binding.btnCtrlSubtitle.text = ""
        binding.btnCtrlDanmaku.text = ""
        binding.btnCtrlMore.text = ""
        refreshQuickBarIconAlpha()
    }

    internal fun refreshQuickBarIconAlpha() {
        binding.btnCtrlSubtitle.alpha = if (binding.btnCtrlSubtitle.hasFocus() || subtitleManager.activeTrack != null) 1.0f else 0.55f
        binding.btnCtrlDanmaku.alpha = if (binding.btnCtrlDanmaku.hasFocus() || authStorage.danmakuEnabled) 1.0f else 0.50f
    }

    internal fun activeShelfTabButton(): View = when (shelfTabMode) {
        1 -> if (binding.btnShelfTabEpisodes.visibility == View.VISIBLE) binding.btnShelfTabEpisodes else binding.btnShelfTabRelated
        2 -> if (binding.btnShelfTabUpVideos.visibility == View.VISIBLE) binding.btnShelfTabUpVideos else binding.btnShelfTabRelated
        else -> binding.btnShelfTabRelated
    }

    internal fun focusCtrlQuickBar() {
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        setCtrlQuickBarFocusable(true)
        val remembered = if (lastFocusedCtrlBtnId != View.NO_ID) {
            binding.layoutCtrlQuickBar.findViewById<View>(lastFocusedCtrlBtnId)
                ?.takeIf { it.visibility == View.VISIBLE }
        } else null
        val target = when {
            remembered != null -> remembered
            isTvChannelMode && binding.btnCtrlNextChannel.visibility == View.VISIBLE -> binding.btnCtrlNextChannel
            else -> binding.btnCtrlQuality
        }
        target.requestFocus()
        binding.layoutCtrlQuickBar.post {
            if (isFinishing || isDestroyed || !target.isAttachedToWindow) return@post
            if (isCustomControllerVisible() &&
                binding.layoutCtrlQuickBar.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS &&
                !target.hasFocus()
            ) {
                target.requestFocus()
            }
        }
        scheduleQuickBarIdleHide()
    }

    internal fun scheduleQuickBarIdleHide() {
        binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
        if (player?.isPlaying == true && !isScrubbing && isFocusInCtrlQuickBar()) {
            binding.layoutCustomController.postDelayed(hideQuickBarIdleRunnable, 6500L)
        }
    }

    internal fun updatePlayerBackgroundFocus() {
        val overlayOpen = binding.layoutQuickMenu.visibility == View.VISIBLE ||
            binding.layoutCommentSidebar.visibility == View.VISIBLE ||
            binding.layoutRelatedShelf.visibility == View.VISIBLE
        binding.playerView.descendantFocusability = if (overlayOpen) {
            ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    internal fun sleepTimerLabel(): String = when {
        sleepMode == -1 -> "播完本集后退出"
        sleepMode > 0 -> {
            val remMin = (((sleepEndRealtimeMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 59_999L) / 60_000L).coerceAtLeast(1L)
            "剩余 $remMin 分钟"
        }
        else -> "关闭"
    }


    internal fun abLoopLabel(): String = when {
        abLoopStartMs >= 0L && abLoopEndMs > abLoopStartMs ->
            "A-B ${formatMs(abLoopStartMs)}–${formatMs(abLoopEndMs)}"
        abLoopStartMs >= 0L ->
            "已设 A 点 ${formatMs(abLoopStartMs)}（点击设 B 点）"
        else -> "未设置（点击设 A 点）"
    }

    internal fun clearAbLoop(silent: Boolean = false) {
        abLoopStartMs = -1L
        abLoopEndMs = -1L
        binding.pbCtrlProgress.setAbLoopRange(null, null)
        if (!silent) showNotice("已清除 A-B 区间循环")
    }

    internal fun toggleAbLoopStep() {
        val exo = player ?: return
        val cur = exo.currentPosition.coerceAtLeast(0L)
        when {
            abLoopStartMs < 0L -> {
                abLoopStartMs = cur
                abLoopEndMs = -1L
                showNotice("已设 A 点：${formatMs(cur)}，再次点击设 B 点")
            }
            abLoopEndMs < 0L -> {
                if (cur <= abLoopStartMs + 1000L) {
                    showNotice("B 点需晚于 A 点至少 1 秒")
                } else {
                    abLoopEndMs = cur
                    exo.seekTo(abLoopStartMs)
                    binding.danmakuView.onSeekTo(abLoopStartMs / 1000.0)
                    showNotice("开启 A-B 循环：${formatMs(abLoopStartMs)} ~ ${formatMs(abLoopEndMs)}")
                }
            }
            else -> clearAbLoop(silent = false)
        }
        updateCustomControllerProgress()
    }


    internal fun isDescendantOf(child: View, ancestor: View): Boolean {
        var cur: View? = child
        while (cur != null) {
            if (cur === ancestor) return true
            cur = cur.parent as? View
        }
        return false
    }

    internal fun isFocusInCtrlQuickBar(): Boolean {
        var cur: View? = currentFocus?.parent as? View
        while (cur != null) {
            if (cur.id == binding.layoutCtrlQuickBar.id) return true
            cur = cur.parent as? View
        }
        return false
    }

    internal enum class PlayerOverlay { NONE, CONTROLLER, QUICK_MENU, COMMENTS, RELATED }
    internal var activeOverlay: PlayerOverlay = PlayerOverlay.NONE




    internal val commitSeekRunnable = Runnable { commitScrubSeek() }

    internal fun stepScrub(direction: Int, repeat: Int) {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val stepSec = when {
            repeat >= 10 -> authStorage.seekStepSec * 3L
            repeat >= 4 -> authStorage.seekStepSec * 2L
            else -> authStorage.seekStepSec.toLong()
        }
        if (!isScrubbing) {
            isScrubbing = true
            scrubKeyHeld = false
            scrubTargetMs = exo.currentPosition.coerceAtLeast(0L)
            scrubAccumDeltaSec = 0L
        }
        if (repeat > 0) scrubKeyHeld = true
        val raw = scrubTargetMs + direction * stepSec * 1000L
        scrubTargetMs = if (dur > 0L) raw.coerceIn(0L, dur) else raw.coerceAtLeast(0L)
        scrubAccumDeltaSec += direction * stepSec

        val deltaLabel = if (scrubAccumDeltaSec >= 0L) "+${scrubAccumDeltaSec}s" else "${scrubAccumDeltaSec}s"
        showCustomController()
        showSeekPreview(scrubTargetMs, deltaLabel)
        binding.layoutCustomController.removeCallbacks(commitSeekRunnable)
        val commitDelay = com.bililitetv.ui.player.PlayerKeyRouter.scrubCommitDelayMs(scrubKeyHeld)
        binding.layoutCustomController.postDelayed(commitSeekRunnable, commitDelay)
    }

    internal fun commitScrubSeek() {
        binding.layoutCustomController.removeCallbacks(commitSeekRunnable)
        if (!isScrubbing) return
        val target = scrubTargetMs
        isScrubbing = false
        scrubKeyHeld = false
        scrubAccumDeltaSec = 0L
        val exo = player ?: return
        val targetSec = (target / 1000L).toInt().coerceAtLeast(0)
        seekPerfStartMs = SystemClock.elapsedRealtime()
        seekPerfTargetSec = targetSec
        exo.seekTo(target)
        binding.danmakuView.onSeekTo(target / 1000.0)
        val curCid = cids.getOrNull(currentPartIndex) ?: 0L
        if (curCid > 0L) {
            val targetSeg = (targetSec / 360) + 1
            if (!danmakuCoordinator.isSegmentLoaded(targetSeg)) {
                ensureDanmakuSegmentLoaded(curCid, targetSeg)
            }
        }
        updateCustomControllerProgress()
        if (exo.isPlaying) {
            binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
            binding.layoutCustomController.postDelayed(hideControllerRunnable, 3200L)
        }
    }

    internal fun cancelScrubbing() {
        binding.layoutCustomController.removeCallbacks(commitSeekRunnable)
        if (!isScrubbing) return
        isScrubbing = false
        scrubKeyHeld = false
        scrubAccumDeltaSec = 0L
        binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
        binding.layoutSeekPreview.visibility = View.GONE
        updateCustomControllerProgress()
    }

    internal val hideNoticeRunnable = Runnable {
        binding.tvSponsorNotice.animate().cancel()
        binding.tvSponsorNotice.animate()
            .alpha(0f)
            .setDuration(200L)
            .withEndAction { binding.tvSponsorNotice.visibility = View.GONE }
            .start()
    }
    internal val hideHudRunnable = Runnable { binding.layoutTopHud.visibility = View.GONE }
    internal val hideControllerRunnable = Runnable { if (!isFocusInCtrlQuickBar() && !isScrubbing) hideCustomController() }
    internal val hideQuickBarIdleRunnable = Runnable {
        if (player?.isPlaying == true && !isScrubbing && (isCustomControllerVisible() || (activeOverlay == PlayerOverlay.NONE && binding.layoutTopHud.visibility == View.VISIBLE))) {
            hideCustomController()
            binding.layoutTopHud.removeCallbacks(hideHudRunnable)
            binding.layoutTopHud.visibility = View.GONE
        }
    }





    internal fun categoryToZh(category: String): String = when (category) {
        "sponsor" -> "植入广告"
        "selfpromo" -> "推广片段"
        "intro" -> "片头"
        "outro" -> "片尾"
        else -> category
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_MENU -> {
                        setQuickMenuVisible(false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val delta = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) +1 else -1
                        val fid = currentFocus?.id ?: -1
                        if (handleQuickMenuAdjust(fid, delta)) return true
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                            setQuickMenuVisible(false)
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        val f = currentFocus
                        val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
                        if (f != null && isDescendantOf(f, binding.layoutQuickMenu)) {
                            val next = f.focusSearch(dir)
                            if (next == null || !isDescendantOf(next, binding.layoutQuickMenu)) {
                                return true
                            }
                        }
                    }
                }
            } else if (binding.layoutRelatedShelf.visibility == View.VISIBLE) {
                val fid = currentFocus?.id
                val isTab = fid == binding.btnShelfTabRelated.id ||
                    fid == binding.btnShelfTabEpisodes.id ||
                    fid == binding.btnShelfTabUpVideos.id
                val inRv = run {
                    var c: View? = currentFocus
                    var found = false
                    while (c != null) {
                        if (c.id == binding.rvPlayerRelated.id) { found = true; break }
                        c = c.parent as? View
                    }
                    found
                }
                val shelfSpan = (binding.rvPlayerRelated.layoutManager as? GridLayoutManager)?.spanCount ?: 4
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (inRv) {
                            val holder = currentFocus?.let { binding.rvPlayerRelated.findContainingViewHolder(it) }
                            val pos = holder?.bindingAdapterPosition ?: 0
                            if (pos < shelfSpan) {
                                activeShelfTabButton().requestFocus()
                                return true
                            }
                        }
                        if (isTab) {
                            setRelatedShelfVisible(false)
                            updatePlayerEndTime()
                            showCustomController()
                            binding.layoutTopHud.visibility = View.VISIBLE
                            binding.layoutTopHud.removeCallbacks(hideHudRunnable)
                            focusCtrlQuickBar()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (isTab) {
                            val lm = binding.rvPlayerRelated.layoutManager as? GridLayoutManager
                            val firstPos = lm?.findFirstCompletelyVisibleItemPosition()?.takeIf { it >= 0 }
                                ?: lm?.findFirstVisibleItemPosition()?.takeIf { it >= 0 } ?: 0
                            val target = binding.rvPlayerRelated.findViewHolderForAdapterPosition(firstPos)?.itemView
                                ?: binding.rvPlayerRelated.findViewHolderForAdapterPosition(0)?.itemView
                            target?.requestFocus()
                            return true
                        }
                        if (inRv) {
                            val holder = currentFocus?.let { binding.rvPlayerRelated.findContainingViewHolder(it) }
                            val pos = holder?.bindingAdapterPosition ?: 0
                            val lastIdx = (miniRelatedAdapter.itemCount - 1).coerceAtLeast(0)
                            if (pos / shelfSpan >= lastIdx / shelfSpan) return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (isTab && fid == binding.btnShelfTabRelated.id) return true
                        if (inRv) {
                            val holder = currentFocus?.let { binding.rvPlayerRelated.findContainingViewHolder(it) }
                            val pos = holder?.bindingAdapterPosition ?: 0
                            if (pos % shelfSpan == 0) return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (isTab) {
                            val rightmostId = when {
                                binding.btnShelfTabUpVideos.visibility == View.VISIBLE -> binding.btnShelfTabUpVideos.id
                                binding.btnShelfTabEpisodes.visibility == View.VISIBLE -> binding.btnShelfTabEpisodes.id
                                else -> binding.btnShelfTabRelated.id
                            }
                            if (fid == rightmostId) return true
                        }
                        if (inRv) {
                            val holder = currentFocus?.let { binding.rvPlayerRelated.findContainingViewHolder(it) }
                            val pos = holder?.bindingAdapterPosition ?: 0
                            val lastIdx = (miniRelatedAdapter.itemCount - 1).coerceAtLeast(0)
                            if (pos % shelfSpan == shelfSpan - 1 || pos >= lastIdx) return true
                        }
                    }
                }
            } else if (binding.layoutCommentSidebar.visibility == View.VISIBLE) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (currentFocus?.id == binding.btnCommentSort.id) return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        val f = currentFocus
                        if (f == null) {
                            setCommentSidebarVisible(false)
                            return true
                        }
                        val next = f.focusSearch(View.FOCUS_LEFT)
                        var cur: View? = next
                        var inside = false
                        while (cur != null) {
                            if (cur.id == binding.layoutCommentSidebar.id) { inside = true; break }
                            cur = cur.parent as? View
                        }
                        if (!inside) {
                            setCommentSidebarVisible(false)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val f = currentFocus
                        if (f == null) return true
                        val next = f.focusSearch(View.FOCUS_RIGHT)
                        var cur: View? = next
                        var inside = false
                        while (cur != null) {
                            if (cur.id == binding.layoutCommentSidebar.id) { inside = true; break }
                            cur = cur.parent as? View
                        }
                        if (!inside) return true
                    }
                }
            } else if (isFocusInCtrlQuickBar()) {
                scheduleQuickBarIdleHide()
                if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    val fid = currentFocus?.id
                    val leftmostId = if (isTvChannelMode && binding.btnCtrlNextChannel.visibility == View.VISIBLE) {
                        binding.btnCtrlNextChannel.id
                    } else {
                        binding.btnCtrlQuality.id
                    }
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && fid == leftmostId) return true
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && fid == binding.btnCtrlMore.id) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val exo = player ?: return super.onKeyDown(keyCode, event)
        if (isAudioOnlyMode) {
            return when (com.bililitetv.ui.player.PlayerKeyRouter.routeAudioOnlyKey(keyCode)) {
                com.bililitetv.ui.player.AudioOnlyKeyAction.PASSTHROUGH_SYSTEM -> super.onKeyDown(keyCode, event)
                com.bililitetv.ui.player.AudioOnlyKeyAction.TOGGLE_PLAY_PAUSE -> {
                    if (exo.isPlaying) {
                        exo.pause()
                        showNotice("纯音频模式 · 已暂停")
                    } else {
                        if (com.bililitetv.ui.player.PlayerKeyRouter.shouldSeekToStartOnPlay(
                                isPlaying = false,
                                isEnded = exo.playbackState == Player.STATE_ENDED
                            )
                        ) {
                            exo.seekTo(0L)
                            binding.danmakuView.onSeekTo(0.0)
                        }
                        exo.play()
                        showNotice("纯音频模式 · 继续播放")
                    }
                    true
                }
                com.bililitetv.ui.player.AudioOnlyKeyAction.SEEK_BACK -> {
                    val target = (exo.currentPosition - authStorage.seekStepSec * 1000L).coerceAtLeast(0L)
                    exo.seekTo(target)
                    binding.danmakuView.onSeekTo(target / 1000.0)
                    showNotice("快退至 ${formatMs(target)}")
                    true
                }
                com.bililitetv.ui.player.AudioOnlyKeyAction.SEEK_FORWARD -> {
                    val rawTarget = exo.currentPosition + authStorage.seekStepSec * 1000L
                    val target = if (exo.duration > 0L) rawTarget.coerceAtMost(exo.duration) else rawTarget
                    exo.seekTo(target)
                    binding.danmakuView.onSeekTo(target / 1000.0)
                    showNotice("快进至 ${formatMs(target)}")
                    true
                }
                com.bililitetv.ui.player.AudioOnlyKeyAction.EXIT_AUDIO_ONLY -> {
                    toggleAudioOnlyMode(false)
                    true
                }
            }
        }
        if (binding.layoutRelatedShelf.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                val fid = currentFocus?.id
                if (fid == binding.btnShelfTabRelated.id ||
                    fid == binding.btnShelfTabEpisodes.id ||
                    fid == binding.btnShelfTabUpVideos.id
                ) {
                    setRelatedShelfVisible(false)
                    return true
                }
            }
            return super.onKeyDown(keyCode, event)
        }
        if (binding.layoutCommentSidebar.visibility == View.VISIBLE) {
            return super.onKeyDown(keyCode, event)
        }
        if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                setQuickMenuVisible(false)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) +1 else -1
                val fid = currentFocus?.id ?: -1
                if (handleQuickMenuAdjust(fid, delta)) return true
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isScrubbing) {
                    commitScrubSeek()
                    return true
                }
                if ((event?.repeatCount ?: 0) > 0) return true
                togglePlayPauseNow(exo)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (isScrubbing) {
                    commitScrubSeek()
                    return true
                }
                if (isFocusInCtrlQuickBar()) {
                    return super.onKeyDown(keyCode, event)
                }
                val rc = event?.repeatCount ?: 0
                if (rc == 0) {
                    if (exo.isPlaying) {
                        pendingOkShortToggle = true
                        okLongPressJob?.cancel()
                        okLongPressJob = lifecycleScope.launch {
                            delay(360L)
                            if (pendingOkShortToggle) {
                                pendingOkShortToggle = false
                                startTempFastForward()
                            }
                        }
                    } else {
                        togglePlayPauseNow(exo)
                    }
                } else if (rc >= 2 && !isTempFastForwardActive && exo.isPlaying) {
                    pendingOkShortToggle = false
                    okLongPressJob?.cancel()
                    startTempFastForward()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isFocusInCtrlQuickBar()) return super.onKeyDown(keyCode, event)
                stepScrub(+1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isFocusInCtrlQuickBar()) return super.onKeyDown(keyCode, event)
                stepScrub(-1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                cancelScrubbing()
                setQuickMenuVisible(true)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isScrubbing) {
                    commitScrubSeek()
                    return true
                }
                if (lastSponsorUndoMs >= 0L && System.currentTimeMillis() <= lastSponsorUndoExpireAt) {
                    val undoTarget = lastSponsorUndoMs
                    lastSponsorUndoMs = -1L
                    lastSponsorUndoExpireAt = 0L
                    exo.seekTo(undoTarget)
                    binding.danmakuView.onSeekTo(undoTarget / 1000.0)
                    showCustomController()
                    showNotice("已撤销空降跳过")
                } else if (resumeRestartExpireAt > 0L && System.currentTimeMillis() <= resumeRestartExpireAt) {
                    resumeRestartExpireAt = 0L
                    exo.seekTo(0L)
                    binding.danmakuView.onSeekTo(0.0)
                    showCustomController()
                    showNotice("已从头开始播放")
                } else if (isFocusInCtrlQuickBar() || isCustomControllerVisible() || binding.layoutTopHud.visibility == View.VISIBLE) {
                    hideCustomController()
                    binding.layoutTopHud.removeCallbacks(hideHudRunnable)
                    binding.layoutTopHud.visibility = View.GONE
                } else if (isTvChannelMode) {
                    zapChannel(-1)
                } else {
                    updatePlayerEndTime()
                    showCustomController()
                    binding.layoutTopHud.visibility = View.VISIBLE
                    hideTopHudDelayed()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isScrubbing) {
                    commitScrubSeek()
                }
                if (isCustomControllerVisible() && isFocusInCtrlQuickBar()) {
                    hideCustomController()
                    binding.layoutTopHud.removeCallbacks(hideHudRunnable)
                    binding.layoutTopHud.visibility = View.GONE
                    if (isTvChannelMode) shelfTabMode = 0
                    setRelatedShelfVisible(true)
                } else if (isTvChannelMode && !isCustomControllerVisible()) {
                    zapChannel(+1)
                } else {
                    updatePlayerEndTime()
                    showCustomController()
                    binding.layoutTopHud.visibility = View.VISIBLE
                    binding.layoutTopHud.removeCallbacks(hideHudRunnable)
                    focusCtrlQuickBar()
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (!exo.isPlaying) {
                    exo.play()
                    showCustomController()
                    showCenterFeedback(isPlaying = true)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (exo.isPlaying) {
                    exo.pause()
                    showCustomController()
                    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
                    showCenterFeedback(isPlaying = false)
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                stepScrub(+1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                stepScrub(-1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (isTvChannelMode) {
                    zapChannel(+1)
                } else if (currentPartIndex + 1 < cids.size) {
                    currentPartIndex += 1
                    loadPart(currentPartIndex, resumeSec = 0)
                } else if (relatedVideos.isNotEmpty()) {
                    val nextRec = relatedVideos.first()
                    showNotice("切换下一条推荐：${nextRec.title.take(16)}")
                    switchToVideoInPlace(nextRec)
                } else {
                    showNotice("已经是最后一集了")
                }
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (isTvChannelMode) {
                    zapChannel(-1)
                } else if (currentPartIndex > 0) {
                    currentPartIndex -= 1
                    loadPart(currentPartIndex, resumeSec = 0)
                } else if (previousVideoStack.isNotEmpty()) {
                    val prev = previousVideoStack.removeLast()
                    showNotice("返回上一条：${prev.title.take(16)}")
                    switchToVideoInPlace(prev, pushHistory = false)
                } else {
                    showNotice("已经是第一集了")
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    internal fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isScrubbing) {
                    cancelScrubbing()
                    return
                }
                if (binding.layoutUpNextOverlay.visibility == View.VISIBLE) {
                    upNextDismissedForCurrent = true
                    hideUpNextOverlay()
                    showNotice("已取消本次自动连播")
                    return
                }
                if (binding.layoutRelatedShelf.visibility == View.VISIBLE) {
                    setRelatedShelfVisible(false)
                    return
                }
                if (binding.layoutCommentSidebar.visibility == View.VISIBLE) {
                    setCommentSidebarVisible(false)
                    return
                }
                if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
                    setQuickMenuVisible(false)
                    return
                }
                if (isFocusInCtrlQuickBar() || isCustomControllerVisible() || binding.layoutTopHud.visibility == View.VISIBLE) {
                    hideCustomController()
                    binding.layoutTopHud.removeCallbacks(hideHudRunnable)
                    binding.layoutTopHud.visibility = View.GONE
                    return
                }
                if (isAudioOnlyMode) {
                    toggleAudioOnlyMode(false)
                    return
                }
                if (authStorage.confirmBackToExit) {
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs > 2000L) {
                        lastBackPressMs = now
                        showNotice("再按一次返回键退出播放")
                        return
                    }
                }
                reportFinalProgress()
                releasePlayerSilently()
                finish()
            }
        })
    }

    internal fun reportFinalProgress() {
        val posMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val durMs = (player?.duration ?: 0L).coerceAtLeast(0L)
        val posSec = posMs / 1000L
        com.bililitetv.util.WatchProgressStore.record(bvid, posMs, durMs)
        val cid = cids.getOrNull(currentPartIndex) ?: 0L
        if (aid > 0L && cid > 0L && posSec > 3L) {
            val saveAid = aid
            BiliApp.appScope.launch { biliApi.reportHeartbeat(saveAid, cid, posSec) }
        }
    }

    internal fun applyLoudnessBoost() {
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
        val gainMb = boostGainMb.getOrElse(boostLevelIndex) { 0 }
        if (gainMb <= 0) return
        val sessionId = player?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        runCatching {
            loudnessEnhancer = LoudnessEnhancer(sessionId).apply {
                setTargetGain(gainMb)
                enabled = true
            }
        }
    }

    internal fun releasePlayerSilently() {
        audioFadeJob?.cancel()
        audioFadeJob = null
        stopTempFastForward(restoreSpeed = false)
        binding.root.keepScreenOn = false
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
        val exo = player ?: return
        player = null
        runCatching {
            exo.volume = 0f
            exo.playWhenReady = false
            exo.pause()
            exo.stop()
            exo.clearMediaItems()
        }
        binding.playerView.player = null
        runCatching { exo.release() }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (com.bililitetv.ui.player.PlayerKeyRouter.shouldCommitScrubOnKeyUp(keyCode, isScrubbing, scrubKeyHeld)) {
            commitScrubSeek()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            okLongPressJob?.cancel()
            okLongPressJob = null
            if (isTempFastForwardActive) {
                stopTempFastForward(restoreSpeed = true)
                return true
            }
            if (pendingOkShortToggle) {
                pendingOkShortToggle = false
                player?.let { togglePlayPauseNow(it) }
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun togglePlayPauseNow(exo: ExoPlayer) {
        if (exo.isPlaying) {
            exo.pause()
            updatePlayerEndTime()
            showCustomController()
            binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
            binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
            binding.layoutTopHud.visibility = View.VISIBLE
            binding.layoutTopHud.removeCallbacks(hideHudRunnable)
            binding.tvCtrlPlayState.text = "▶"
            showCenterFeedback(isPlaying = false)
        } else {
            if (com.bililitetv.ui.player.PlayerKeyRouter.shouldSeekToStartOnPlay(
                    isPlaying = false,
                    isEnded = exo.playbackState == Player.STATE_ENDED
                )
            ) {
                exo.seekTo(0L)
                binding.danmakuView.onSeekTo(0.0)
            }
            fadeInPlayerAudio()
            exo.play()
            showCustomController()
            binding.tvCtrlPlayState.text = "❚❚"
            binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
            binding.layoutCustomController.postDelayed(hideControllerRunnable, 3600L)
            hideTopHudDelayed()
            showCenterFeedback(isPlaying = true)
        }
    }

    private fun startTempFastForward() {
        val exo = player ?: return
        if (!exo.isPlaying || isTempFastForwardActive) return
        speedBeforeTempFastForward = speedSteps.getOrElse(speedIndex) { 1.0f }
        val boostSpeed = if (speedBeforeTempFastForward >= 2.0f) 3.0f else 2.0f
        isTempFastForwardActive = true
        exo.setPlaybackSpeed(boostSpeed)
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.tvSponsorNotice.animate().cancel()
        binding.tvSponsorNotice.text = "▶▶ ${boostSpeed}× 长按倍速快进中（松开恢复）"
        binding.tvSponsorNotice.alpha = 1f
        binding.tvSponsorNotice.visibility = View.VISIBLE
    }

    private fun stopTempFastForward(restoreSpeed: Boolean) {
        okLongPressJob?.cancel()
        okLongPressJob = null
        pendingOkShortToggle = false
        if (!isTempFastForwardActive) return
        isTempFastForwardActive = false
        if (restoreSpeed) {
            applyPlaybackSpeed(speedBeforeTempFastForward)
        }
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.tvSponsorNotice.visibility = View.GONE
    }

    internal fun fadeInPlayerAudio(durationMs: Long = 200L) {
        val exo = player ?: return
        audioFadeJob?.cancel()
        exo.volume = 0.05f
        audioFadeJob = lifecycleScope.launch {
            val steps = 10
            val stepDelay = (durationMs / steps).coerceAtLeast(12L)
            for (i in 1..steps) {
                delay(stepDelay)
                val p = player ?: break
                p.volume = (i.toFloat() / steps.toFloat()).coerceIn(0.05f, 1.0f)
            }
        }
    }

    internal fun takePrefetchedStream(key: String): PlayStreamInfo? {
        val entry = prefetchedStreams.remove(key)
        if (entry != null && System.currentTimeMillis() - entry.first <= 240_000L) {
            return entry.second
        }
        return com.bililitetv.util.StreamPrefetchCache.takeByKey(key)
    }

    private fun prefetchShelfCoversAhead(focusedPos: Int) {
        if (isFinishing || isDestroyed || focusedPos < 0) return
        val items = miniRelatedAdapter.currentItems()
        if (items.isEmpty()) return
        val span = (binding.rvPlayerRelated.layoutManager as? GridLayoutManager)?.spanCount ?: 4
        val start = focusedPos + 1
        val end = (start + span * 2).coerceAtMost(items.size)
        val loader = applicationContext.imageLoader
        for (i in start until end) {
            val cover = com.bililitetv.util.ImageUrlOptimizer.forMiniCover(items[i].coverUrl)
            if (cover.isBlank() || !prefetchedShelfCovers.add(cover)) continue
            if (prefetchedShelfCovers.size > 128) {
                val iter = prefetchedShelfCovers.iterator()
                repeat(32) { if (iter.hasNext()) { iter.next(); iter.remove() } }
            }
            loader.enqueue(
                coil.request.ImageRequest.Builder(applicationContext)
                    .data(cover)
                    .size(MiniRelatedAdapter.MINI_COVER_WIDTH, MiniRelatedAdapter.MINI_COVER_HEIGHT)
                    .allowRgb565(true)
                    .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
                    .diskCachePolicy(coil.request.CachePolicy.ENABLED)
                    .build()
            )
        }
    }

    private fun scheduleShelfFocusStreamPrefetch(item: VideoItem) {
        shelfFocusPrefetchJob?.cancel()
        if (item.roomId > 0L || item.seasonId > 0L) return
        val targetBvid = item.bvid.takeIf { it.startsWith("BV", ignoreCase = true) } ?: bvid
        if (!targetBvid.startsWith("BV", ignoreCase = true)) return
        val qn = currentQn
        val epId = if (shelfTabMode == 1 && item.cid > 0L) {
            val idx = cids.indexOf(item.cid)
            if (idx >= 0) epIds.getOrNull(idx) ?: 0L else 0L
        } else 0L
        if (item.cid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(targetBvid, item.cid, qn)) return
        if (item.cid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(targetBvid, qn)) return
        shelfFocusPrefetchJob = lifecycleScope.launch {
            delay(260L)
            if (isFinishing || isDestroyed || binding.layoutRelatedShelf.visibility != View.VISIBLE) return@launch
            runCatching {
                val resolvedCid = if (item.cid > 0L) item.cid else biliApi.fetchVideoDetail(targetBvid).cid
                if (resolvedCid <= 0L || isFinishing || isDestroyed) return@runCatching
                if (com.bililitetv.util.StreamPrefetchCache.containsFresh(targetBvid, resolvedCid, qn)) return@runCatching
                val info = biliApi.fetchPlayStream(targetBvid, resolvedCid, qn, epId = epId)
                if (!isFinishing && !isDestroyed) {
                    com.bililitetv.util.StreamPrefetchCache.put(targetBvid, resolvedCid, qn, info)
                    BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }
        }
    }

    private fun scheduleNextStreamPrefetch(delayMs: Long = 0L) {
        val nextBvid: String
        val nextCid: Long
        val nextEpId: Long
        if (currentPartIndex + 1 < cids.size) {
            nextBvid = bvids.getOrNull(currentPartIndex + 1)?.takeIf { it.isNotBlank() } ?: bvid
            nextCid = cids[currentPartIndex + 1]
            nextEpId = epIds.getOrNull(currentPartIndex + 1) ?: 0L
        } else if (!isTvChannelMode && relatedVideos.isNotEmpty()) {
            val firstRel = relatedVideos.first()
            nextBvid = firstRel.bvid
            nextCid = firstRel.cid
            nextEpId = 0L
        } else {
            return
        }
        if (nextBvid.isBlank()) return
        val qn = currentQn
        val key = "$nextBvid:$nextCid:$qn"
        if (nextCid > 0L && prefetchedStreams.containsKey(key)) return
        if ((nextCid > 0L && com.bililitetv.util.StreamPrefetchCache.containsFresh(nextBvid, nextCid, qn)) || (nextCid <= 0L && com.bililitetv.util.StreamPrefetchCache.containsFreshForBvid(nextBvid, qn))) return

        prefetchNextJob?.cancel()
        prefetchNextJob = lifecycleScope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (isFinishing || isDestroyed) return@launch
            runCatching {
                val resolvedCid = if (nextCid > 0L) nextCid else biliApi.fetchVideoDetail(nextBvid).cid
                if (resolvedCid <= 0L || isFinishing || isDestroyed) return@runCatching
                val resolvedKey = "$nextBvid:$resolvedCid:$qn"
                if (prefetchedStreams.containsKey(resolvedKey)) return@runCatching
                if (com.bililitetv.util.StreamPrefetchCache.containsFresh(nextBvid, resolvedCid, qn)) return@runCatching
                val info = biliApi.fetchPlayStream(nextBvid, resolvedCid, qn, epId = nextEpId)
                if (isFinishing || isDestroyed) return@runCatching
                if (prefetchedStreams.size >= 4) {
                    val oldest = prefetchedStreams.keys.firstOrNull()
                    if (oldest != null) prefetchedStreams.remove(oldest)
                }
                prefetchedStreams[resolvedKey] = System.currentTimeMillis() to info
                com.bililitetv.util.StreamPrefetchCache.put(nextBvid, resolvedCid, qn, info)
                BiliApp.httpClient.prewarmStreamConnections(info.videoUrls.firstOrNull(), info.audioUrls.firstOrNull())
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
            }
        }
    }

    override fun onPause() {
        stopTempFastForward(restoreSpeed = true)
        audioFadeJob?.cancel()
        audioFadeJob = null
        super.onPause()
        if (isFinishing) {
            reportFinalProgress()
            releasePlayerSilently()
        }
    }

    override fun onStart() {
        super.onStart()
        if (wasPlayingBeforeStop && !isFinishing) {
            wasPlayingBeforeStop = false
            fadeInPlayerAudio()
            player?.play()
        }
    }

    override fun onStop() {
        super.onStop()
        cancelScrubbing()
        if (isFinishing) {
            releasePlayerSilently()
        } else {
            binding.root.removeCallbacks(bufferingWatchdogRunnable)
            wasPlayingBeforeStop = wasPlayingBeforeStop || (player?.playWhenReady == true)
            reportFinalProgress()
            player?.pause()
        }
    }


    internal fun formatMs(ms: Long): String {
        return formatMsFast(ms)
    }


    internal fun applyPlaybackSpeed(speed: Float, persist: Boolean = true) {
        player?.playbackParameters = PlaybackParameters(speed, 1.0f)
        binding.danmakuView.playbackSpeed = speed
        if (persist && authStorage.rememberPlaybackSpeed) {
            authStorage.lastPlaybackSpeed = speed
        }
    }

    internal fun applyCloudResumeNow(targetMs: Long) {
        val exo = player ?: return
        if (exo.currentPosition >= 8000L) return
        val dur = exo.duration
        if (dur > 0L && dur <= targetMs + 10_000L) return
        pendingSkipIntroSec = 0
        exo.seekTo(targetMs)
        binding.danmakuView.onSeekTo(targetMs / 1000.0)
        val curCid = cids.getOrNull(currentPartIndex) ?: 0L
        if (curCid > 0L) ensureDanmakuSegmentLoaded(curCid, ((targetMs / 1000L) / 360L).toInt() + 1)
        resumeRestartExpireAt = System.currentTimeMillis() + 6500L
        showNotice("云端续播 ${formatMs(targetMs)}（按上键从头播放）")
    }

    internal fun applyPlayEndMode() {
        player?.repeatMode = if (!isTvChannelMode && authStorage.playEndMode == 1 && sleepMode != -1) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    internal fun applyResizeMode() {
        binding.playerView.resizeMode = when (authStorage.videoResizeMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    internal fun resizeModeLabel(): String = when (authStorage.videoResizeMode) {
        1 -> "铺满裁切"
        2 -> "拉伸填充"
        else -> "原始比例"
    }

    internal fun toggleAudioOnlyMode(enable: Boolean) {
        isAudioOnlyMode = enable
        binding.layoutAudioOnly.visibility = if (enable) View.VISIBLE else View.GONE
        binding.tvAudioOnlyTitle.text = binding.tvPlayerTitle.text
        player?.let { exo ->
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, enable)
                .build()
        }
        if (!enable) showNotice("已恢复画面播放")
    }






    private var zapFetchJob: Job? = null

    internal fun zapChannel(delta: Int) {
        val next = BiliApp.tvChannelFeed.step(delta)
        if (next == null) {
            if (delta < 0) {
                showNotice("已经是第一个频道了")
            } else {
                if (zapFetchJob?.isActive == true) return
                showNotice("正在加载更多推荐频道…")
                zapFetchJob = lifecycleScope.launch {
                    BiliApp.tvChannelFeed.ensureBufferAndPrefetch(biliApi, currentQn)
                    if (isFinishing || isDestroyed) return@launch
                    val fetchedNext = BiliApp.tvChannelFeed.step(+1)
                    if (fetchedNext != null) {
                        switchToChannelItem(fetchedNext)
                    } else {
                        showNotice("暂时没有更多推荐视频，请稍后再试")
                    }
                }
            }
            return
        }
        switchToChannelItem(next)
    }

    internal fun switchToChannelItem(item: com.bililitetv.model.VideoItem) {
        reportFinalProgress()
        runCatching { player?.pause() }
        binding.danmakuView.setDanmakuList(emptyList())
        hideCustomController()
        bvid = item.bvid
        aid = item.aid
        upMid = item.upMid
        authorName = item.author
        pubDateSec = item.pubDateSec
        currentCoverUrl = item.coverUrl
        binding.tvPlayerTitle.text = item.title
        if (item.coverUrl.isNotBlank()) showChannelBackdrop(item.coverUrl)
        binding.layoutTopHud.visibility = View.VISIBLE
        hideTopHudDelayed()
        bvids = emptyArray()
        aids = longArrayOf()
        epIds = longArrayOf()
        val cachedCid = if (item.cid > 0L) item.cid else BiliApp.tvChannelFeed.getPrefetchedCid(item.bvid)
        cids = if (cachedCid > 0L) longArrayOf(cachedCid) else longArrayOf()
        partTitles = emptyArray()
        partCovers = emptyArray()
        currentPartIndex = 0
        showNotice("随心看 #${BiliApp.tvChannelFeed.channelNumber()} · ${item.title.take(18)}")
        loadPart(0, resumeSec = 0)
    }





    override fun onDestroy() {
        binding.ivChannelBackdrop.animate().cancel()
        binding.tvSponsorNotice.animate().cancel()
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
        binding.layoutCustomController.removeCallbacks(commitSeekRunnable)
        binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
        binding.root.removeCallbacks(bufferingWatchdogRunnable)
        partSessionGen += 1L
        zapFetchJob?.cancel()
        loadPartJob?.cancel()
        metaLoadJob?.cancel()
        onlineLoadJob?.cancel()
        videoshotLoadJob?.cancel()
        sponsorLoadJob?.cancel()
        relatedLoadJob?.cancel()
        heatmapComputeJob?.cancel()
        heatmapBackfillJob?.cancel()
        heatmapRawSegments.clear()
        if (::danmakuCoordinator.isInitialized) danmakuCoordinator.cancelAll()
        commentsLoadJob?.cancel()
        seekPreviewJob?.cancel()
        videoshotPreviewer.release()
        tickJob?.cancel()
        heartbeatJob?.cancel()
        releasePlayerSilently()
        super.onDestroy()
    }

    internal fun applyDanmakuStyleFromPrefs() {
        binding.danmakuView.configureStyle(
            sizeSp = authStorage.danmakuTextSizeSp,
            alphaRatio = authStorage.danmakuAlpha,
            displayAreaRatio = authStorage.danmakuAreaRatio,
            speedFactor = authStorage.danmakuSpeedFactor,
            maxOnScreen = authStorage.danmakuMaxCount,
            strokeWidthPx = authStorage.danmakuStrokeWidth,
            bold = authStorage.danmakuBold,
            lineSpacing = authStorage.danmakuLineSpacing,
            blockTop = authStorage.danmakuBlockTop,
            blockBottom = authStorage.danmakuBlockBottom,
            blockScroll = authStorage.danmakuBlockScroll
        )
    }





    internal fun switchToVideoInPlace(next: VideoItem, pushHistory: Boolean = true) {
        if (pushHistory && bvid.isNotBlank() && bvid != next.bvid) {
            if (previousVideoStack.size >= 20) previousVideoStack.removeFirst()
            previousVideoStack.addLast(
                VideoItem(
                    bvid = bvid,
                    aid = aid,
                    cid = cids.getOrNull(currentPartIndex) ?: 0L,
                    title = binding.tvPlayerTitle.text?.toString().orEmpty(),
                    coverUrl = currentCoverUrl,
                    author = authorName,
                    durationSec = 0,
                    viewCount = 0L,
                    upMid = upMid,
                    pubDateSec = pubDateSec
                )
            )
        }
        reportFinalProgress()
        runCatching { player?.pause() }
        binding.danmakuView.setDanmakuList(emptyList())
        relatedVideos = emptyList()
        upMoreVideos = emptyList()
        upMoreVideosMid = 0L
        lastShelfRenderKey = ""
        shelfTabMode = 0
        bvid = next.bvid
        aid = next.aid
        upMid = next.upMid
        authorName = next.author
        pubDateSec = next.pubDateSec
        currentCoverUrl = next.coverUrl
        binding.tvPlayerTitle.text = next.title
        binding.layoutTopHud.visibility = View.VISIBLE
        hideTopHudDelayed()
        bvids = emptyArray()
        aids = longArrayOf()
        epIds = longArrayOf()
        cids = if (next.cid > 0L) longArrayOf(next.cid) else longArrayOf()
        partTitles = emptyArray()
        partCovers = emptyArray()
        currentPartIndex = 0
        loadPart(0, resumeSec = 0)
    }



    internal fun loadMorePlayerRelatedVideos() {
        if (isLoadingMorePlayerRelated || !playerRelatedHasMore) return
        val seed = relatedVideos.lastOrNull()?.bvid ?: return
        val reqGen = partSessionGen
        isLoadingMorePlayerRelated = true
        lifecycleScope.launch {
            try {
                runCatching { biliApi.fetchRelatedVideos(seed) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .onSuccess { fetched ->
                        if (reqGen != partSessionGen || isFinishing || isDestroyed) return@onSuccess
                        val more = fetched.filter { playerRelatedSeenBvids.add(it.bvid) }
                        if (more.isEmpty()) {
                            playerRelatedHasMore = false
                        } else {
                            relatedVideos = relatedVideos + more
                            if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 0) {
                                miniRelatedAdapter.append(more)
                            }
                        }
                    }
            } finally {
                if (reqGen == partSessionGen) {
                    isLoadingMorePlayerRelated = false
                }
            }
        }
    }
}
