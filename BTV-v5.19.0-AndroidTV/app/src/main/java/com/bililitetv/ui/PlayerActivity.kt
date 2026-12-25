package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import com.bililitetv.model.VideoItem
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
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
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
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
    internal var currentCoverUrl: String = ""
    internal var wasPlayingBeforeStop: Boolean = false
    internal var bvids: Array<String> = emptyArray()
    internal var aids: LongArray = longArrayOf()
    internal var epIds: LongArray = longArrayOf()
    internal var cids: LongArray = longArrayOf()
    internal var partTitles: Array<String> = emptyArray()
    internal var currentPartIndex: Int = 0

    internal var currentStreamInfo: PlayStreamInfo? = null
    internal var cdnIndex = 0
    internal var usingFallbackAudio = false
    internal lateinit var videoshotPreviewer: VideoshotPreviewer
    internal var upMid: Long = 0L
    internal lateinit var subtitleManager: SubtitleManager
    internal var chapters: List<VideoChapter> = emptyList()
    internal var relatedVideos: List<VideoItem> = emptyList()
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
    internal var isTempFastForward = false
    internal var isTvChannelMode = false
    internal var pendingSkipIntroSec = 0
    internal var pendingCloudResumeMs = 0L
    internal var commentSortMode = 3 // 3=热度, 2=最新
    internal var sidebarCommentCursor = 0
    internal var sidebarCommentsEnd = false
    internal var sidebarCommentsLoading = false
    internal var pendingRightKeyPress = false
    internal var partSessionGen: Long = 0L
    internal var loadPartJob: Job? = null
    internal var metaLoadJob: Job? = null
    internal var onlineLoadJob: Job? = null
    internal var videoshotLoadJob: Job? = null
    internal var sponsorLoadJob: Job? = null
    internal var relatedLoadJob: Job? = null
    internal lateinit var danmakuCoordinator: com.bililitetv.ui.player.PlayerDanmakuCoordinator
    internal var commentsLoadJob: Job? = null
    internal var hasRefreshedExpiredStream = false
    internal var lastStatsUpdateMs = 0L

    internal var seekPreviewJob: Job? = null
    internal val hideSeekPreviewRunnable = Runnable { binding.layoutSeekPreview.visibility = View.GONE }
    internal var sponsorSegments: List<SkipSegment> = emptyList()
    internal val skippedSegmentKeys = HashSet<String>()

    internal var availableQns: List<Int> = listOf(120, 116, 80, 64)
    internal var currentQn: Int = 120
    internal var currentQualityLabel: String = ""

    internal val speedSteps = floatArrayOf(
        0.5f, 0.75f, 1.0f, 1.1f, 1.25f, 1.4f, 1.5f, 1.6f, 1.75f, 2.0f, 2.25f, 2.5f, 3.0f, 3.5f, 4.0f
    )
    internal val quickSpeedPresets = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f, 4.0f)
    internal var speedIndex = 2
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
            lifecycleScope.launch { cloudDanmakuFilters = biliApi.fetchCloudDanmakuFilters() }
        }

        bvid = intent.getStringExtra(EXTRA_BVID).orEmpty()
        aid = intent.getLongExtra(EXTRA_AID, 0L)
        authorName = intent.getStringExtra(EXTRA_AUTHOR).orEmpty()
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
            onNearEnd = { loadPlayerSidebarComments(reset = false) }
        )
        binding.rvPlayerComments.layoutManager = LinearLayoutManager(this)
        binding.rvPlayerComments.adapter = sidebarCommentAdapter
        (binding.rvPlayerComments.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false

        miniRelatedAdapter = MiniRelatedAdapter { item ->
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
            switchToVideoInPlace(item)
        }
        binding.rvPlayerRelated.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvPlayerRelated.adapter = miniRelatedAdapter
        (binding.rvPlayerRelated.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.btnShelfTabRelated.setOnClickListener {
            shelfTabMode = 0
            refreshRelatedShelfContent()
        }
        binding.btnShelfTabEpisodes.setOnClickListener {
            shelfTabMode = 1
            refreshRelatedShelfContent()
        }
        binding.btnShelfTabUpVideos.setOnClickListener {
            shelfTabMode = 2
            refreshRelatedShelfContent()
            if (upMid > 0L && (upMoreVideosMid != upMid || upMoreVideos.isEmpty())) {
                val targetMid = upMid
                lifecycleScope.launch {
                    val list = runCatching { biliApi.fetchUpSpaceVideos(targetMid, page = 1) }.getOrDefault(emptyList())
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
        binding.btnUpNextNow.setOnClickListener {
            hideUpNextOverlay()
            handlePlaybackEnded()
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
        binding.btnPlayerQuality.setOnClickListener { showQualityPicker() }
        binding.btnPlayerSpeed.setOnClickListener { showSpeedPicker() }
        binding.btnPlayerSubtitle.setOnClickListener { showSubtitlePicker() }
        binding.btnPlayerDanmaku.setOnClickListener {
            authStorage.danmakuEnabled = !authStorage.danmakuEnabled
            binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
            updateMenuLabels()
        }
        binding.btnPlayerAudioTrack.setOnClickListener { showAudioTrackPicker() }
        binding.btnPlayerBoost.setOnClickListener {
            boostLevelIndex = (boostLevelIndex + 1) % boostGainMb.size
            applyLoudnessBoost()
            updateMenuLabels()
            val label = when (boostLevelIndex) {
                1 -> "音量增强已开启 (+6dB)"
                2 -> "音量增强已开启 (+12dB)"
                else -> "音量增强已关闭"
            }
            showNotice("$label")
        }
        binding.btnPlayerUpSpace.setOnClickListener {
            setQuickMenuVisible(false)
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
        binding.btnPlayerDanmakuSettings.setOnClickListener { showDanmakuSettingsModal() }
        binding.btnPlayerRelated.setOnClickListener {
            setQuickMenuVisible(false)
            setRelatedShelfVisible(true)
        }
        binding.btnPlayerInteract.setOnClickListener { showInteractModal() }
        binding.btnPlayerComments.setOnClickListener { toggleCommentSidebar() }
        binding.btnPlayerNextPart.setOnClickListener { showEpisodePicker() }
        binding.btnPlayerChapter.setOnClickListener { showChapterPicker() }
        binding.btnPlayerSendDanmaku.setOnClickListener { showSendDanmakuModal() }
        binding.btnPlayerAudioOnly.setOnClickListener {
            setQuickMenuVisible(false)
            toggleAudioOnlyMode(true)
        }
        binding.btnPlayerMore.setOnClickListener { showMorePlayerSettingsModal() }

        // Progress bar bottom quick-action pills
        binding.btnCtrlQuality.setOnClickListener {
            hideCustomController()
            showQualityPicker()
        }
        binding.btnCtrlSpeed.setOnClickListener {
            hideCustomController()
            showSpeedPicker()
        }
        binding.btnCtrlEpisodes.setOnClickListener {
            hideCustomController()
            showEpisodePicker()
        }
        binding.btnCtrlSubtitle.setOnClickListener {
            hideCustomController()
            showSubtitlePicker()
        }
        binding.btnCtrlDanmaku.setOnClickListener {
            authStorage.danmakuEnabled = !authStorage.danmakuEnabled
            binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
            updateMenuLabels()
            showCustomController()
        }
        binding.btnCtrlMore.setOnClickListener {
            hideCustomController()
            setQuickMenuVisible(true)
        }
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
        binding.btnCommentSort.setOnClickListener {
            commentSortMode = if (commentSortMode == 3) 2 else 3
            binding.btnCommentSort.text = if (commentSortMode == 3) "按热度" else "按最新"
            loadPlayerSidebarComments()
        }
        updateMenuLabels()
    }





    internal fun initPlayer() {
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        // Balanced 4K buffer: smooth 2x-4x playback without eating 400MB+ RAM on TV boxes
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,   // minBufferMs
                45_000,   // maxBufferMs
                1_500,    // bufferForPlaybackMs
                3_000     // bufferForPlaybackAfterRebufferMs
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
            }
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    binding.layoutPlayerLoading.visibility = View.GONE
                    hideChannelBackdrop()
                    hideTopHudDelayed()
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
                binding.layoutPlayerLoading.visibility = View.GONE
                val info = currentStreamInfo
                CrashLogger.logError("PLAYER", "Error bvid=$bvid qn=$currentQn cdn=$cdnIndex: ${error.errorCodeName}", error)
                if (info != null && !usingFallbackAudio && info.fallbackAudioUrls.isNotEmpty()) {
                    usingFallbackAudio = true
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在切换标准 AAC 音轨…"
                    showNotice("当前音轨不兼容，已自动切换标准 AAC")
                    startExoPlayback(info, ((player?.currentPosition ?: 0L) / 1000L).toInt())
                } else if (info != null && cdnIndex + 1 < info.videoUrls.size) {
                    cdnIndex += 1
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在切换备用线路 ${cdnIndex + 1}…"
                    showNotice("当前线路异常，自动切换备用 CDN 线路 ${cdnIndex + 1}")
                    startExoPlayback(info, ((player?.currentPosition ?: 0L) / 1000L).toInt())
                } else if (!hasRefreshedExpiredStream) {
                    hasRefreshedExpiredStream = true
                    val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                    binding.layoutPlayerLoading.visibility = View.VISIBLE
                    binding.tvPlayerStatus.text = "正在刷新视频流地址…"
                    showNotice("流地址可能已过期，正在自动刷新续播…")
                    loadPart(currentPartIndex, resumeSec = posSec)
                } else {
                    TvToast.show(this@PlayerActivity, "播放出错: ${error.message}", 3200L)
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
                lifecycleScope.launch {
                    val related = biliApi.fetchRelatedVideos(bvid)
                    val next = related.firstOrNull() ?: return@launch
                    showNotice("自动连播相关推荐：${next.title}")
                    switchToVideoInPlace(next)
                }
            }
        }
    }

    internal fun loadPart(partIdx: Int, resumeSec: Int) {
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
        danmakuCoordinator.reset(sessionGen)
        commentsLoadJob?.cancel()
        skippedSegmentKeys.clear()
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
        val resolvedPartBvid = bvids.getOrNull(partIdx)?.takeIf { it.isNotBlank() } ?: bvid
        bvid = resolvedPartBvid
        aids.getOrNull(partIdx)?.takeIf { it > 0L }?.let { aid = it }
        relatedLoadJob = lifecycleScope.launch {
            val rel = runCatching { biliApi.fetchRelatedVideos(resolvedPartBvid) }.getOrDefault(emptyList())
            if (sessionGen != partSessionGen) return@launch
            relatedVideos = rel
            if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 0) {
                refreshRelatedShelfContent()
            }
        }
        onlineWatchingText = ""
        resetTempFastForward()
        pendingCloudResumeMs = 0L
        binding.tvSubtitle.visibility = View.GONE
        setCommentSidebarVisible(false)
        sidebarCommentCursor = 0
        sidebarCommentsEnd = false
        sidebarCommentsLoading = false
        sidebarCommentAdapter.submit(emptyList())
        binding.btnPlayerNextPart.visibility = if (cids.size > 1) View.VISIBLE else View.GONE

        sponsorSegments = emptyList()
        if (authStorage.sponsorBlockEnabled) {
            sponsorLoadJob = lifecycleScope.launch {
                sponsorSegments = sponsorBlockApi.fetchSkipSegments(bvid)
                val durSec = ((player?.duration ?: 0L) / 1000.0)
                if (durSec > 1.0) binding.pbCtrlProgress.setSkipSegments(sponsorSegments, durSec)
            }
        }

        loadPartJob = lifecycleScope.launch {
            runCatching {
                val partBvid = bvids.getOrNull(partIdx)?.takeIf { it.isNotBlank() } ?: bvid
                bvid = partBvid
                aids.getOrNull(partIdx)?.takeIf { it > 0L }?.let { aid = it }
                val epId = epIds.getOrNull(partIdx) ?: 0L

                var cid = cids.getOrNull(partIdx) ?: 0L
                if (cid <= 0L) {
                    val d = biliApi.fetchVideoDetail(bvid)
                    aid = d.aid
                    upMid = d.upMid
                    if (binding.tvPlayerTitle.text.isNullOrBlank()) binding.tvPlayerTitle.text = d.title
                    if (authorName.isBlank()) authorName = d.author
                    if (d.pages.size > 1) {
                        cids = d.pages.map { it.cid }.toLongArray()
                        partTitles = d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
                        cid = cids.getOrNull(partIdx) ?: d.cid
                    } else if (d.seasonEpisodes.size > 1 && !isTvChannelMode) {
                        bvids = d.seasonEpisodes.map { it.bvid }.toTypedArray()
                        aids = d.seasonEpisodes.map { it.aid }.toLongArray()
                        cids = d.seasonEpisodes.map { it.cid }.toLongArray()
                        partTitles = d.seasonEpisodes.mapIndexed { i, ep -> "${i + 1}. ${ep.title}" }.toTypedArray()
                        currentPartIndex = bvids.indexOf(bvid).coerceAtLeast(0)
                        cid = cids.getOrNull(currentPartIndex) ?: d.cid
                    } else {
                        cids = d.pages.map { it.cid }.toLongArray()
                        partTitles = d.pages.map { "P${it.page} ${it.partTitle}" }.toTypedArray()
                        cid = cids.getOrNull(partIdx) ?: d.cid
                    }
                }
                videoshotLoadJob = lifecycleScope.launch { videoshotPreviewer.reset(biliApi.fetchVideoshot(bvid)) }
                onlineLoadJob = lifecycleScope.launch {
                    onlineWatchingText = biliApi.fetchOnlineTotal(bvid, cid)
                    updateMenuLabels()
                }
                metaLoadJob = lifecycleScope.launch {
                    val meta = biliApi.fetchPlayerMeta(bvid, cid)
                    chapters = meta.chapters
                    subtitleManager.reset(meta.subtitles)
                    val preferredSub = subtitleManager.pickPreferredTrack(
                        mode = authStorage.subtitleAutoMode,
                        videoTitle = binding.tvPlayerTitle.text?.toString().orEmpty()
                    )
                    if (preferredSub != null) {
                        subtitleManager.selectTrack(preferredSub)
                    }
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
                if (upMid <= 0L || (cids.size <= 1 && !isTvChannelMode)) {
                    lifecycleScope.launch {
                        runCatching { biliApi.fetchVideoDetail(bvid) }.onSuccess { d ->
                            if (upMid <= 0L) upMid = d.upMid
                            if (aid <= 0L) aid = d.aid
                            if (authorName.isBlank()) authorName = d.author
                            if (cids.size <= 1 && !isTvChannelMode && d.seasonEpisodes.size > 1) {
                                bvids = d.seasonEpisodes.map { it.bvid }.toTypedArray()
                                aids = d.seasonEpisodes.map { it.aid }.toLongArray()
                                cids = d.seasonEpisodes.map { it.cid }.toLongArray()
                                partTitles = d.seasonEpisodes.mapIndexed { i, ep -> "${i + 1}. ${ep.title}" }.toTypedArray()
                                currentPartIndex = bvids.indexOf(bvid).coerceAtLeast(0)
                            }
                            updateMenuLabels()
                        }
                    }
                }
                ensureDanmakuSegmentLoaded(cid, (resumeSec / 360) + 1)
                if (isTvChannelMode && currentQn == authStorage.preferredQn) {
                    BiliApp.tvChannelFeed.takePrefetchedStream(bvid)
                        ?: biliApi.fetchPlayStream(bvid, cid, currentQn, epId = epId)
                } else {
                    biliApi.fetchPlayStream(bvid, cid, currentQn, epId = epId)
                }
            }.onSuccess { streamInfo ->
                binding.btnPlayerNextPart.visibility = if (cids.size > 1) View.VISIBLE else View.GONE
                currentStreamInfo = streamInfo
                activeAudioTrackIndex = streamInfo.activeAudioIndex
                currentQn = streamInfo.actualQn
                currentQualityLabel = streamInfo.qualityLabel
                if (streamInfo.availableQns.isNotEmpty()) availableQns = streamInfo.availableQns
                updateMenuLabels()
                startExoPlayback(streamInfo, resumeSec)
                if (isTvChannelMode) {
                    lifecycleScope.launch { BiliApp.tvChannelFeed.ensureBufferAndPrefetch(biliApi, currentQn) }
                }
            }.onFailure { err ->
                if (sessionGen != partSessionGen) return@onFailure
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
        danmakuCoordinator.ensureSegmentLoaded(
            sessionGen = partSessionGen,
            aid = aid,
            cid = cid,
            segIndex = segIndex,
            localKeywords = authStorage.getBlockedKeywordList(),
            cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudDanmakuFilters else emptyList(),
            blockColorful = authStorage.danmakuBlockColorful,
            mergeRepeats = authStorage.danmakuMergeRepeat,
            currentPosSecProvider = { (player?.currentPosition ?: 0L) / 1000.0 }
        ) { mergedSorted, isFirstSegment, posSec ->
            if (isFirstSegment) {
                binding.danmakuView.setDanmakuList(mergedSorted)
                if (posSec > 1.0) binding.danmakuView.onSeekTo(posSec)
            } else {
                binding.danmakuView.updateDanmakuListKeepActive(mergedSorted, posSec)
            }
        }
    }

    internal fun startExoPlayback(streamInfo: PlayStreamInfo, resumeSec: Int, resumeMsOverride: Long = -1L) {
        val exo = player ?: return
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(
                mapOf(
                    "Referer" to BiliHttpClient.REFERER,
                    "User-Agent" to BiliHttpClient.USER_AGENT
                )
            )
            .setAllowCrossProtocolRedirects(true)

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
            showNotice("已从 ${resumeSec}s 续播")
        } else if (!isTvChannelMode && authStorage.skipIntroSec > 0) {
            pendingSkipIntroSec = authStorage.skipIntroSec
        }
        applyPlaybackSpeed(speedSteps[speedIndex])
        exo.playWhenReady = true
    }

    internal fun startMainLoop() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            var lastUiTickMs = 0L
            while (isActive) {
                val exo = player
                val needsHighRate = exo != null && exo.isPlaying && binding.danmakuView.isDanmakuVisible
                delay(if (needsHighRate) 16L else 150L)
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
                            cdnIndex, totalCdn, onlineWatchingText
                        )
                    }

                    // Dynamically pre-load next 6-minute Protobuf danmaku segment
                    val cid = cids.getOrNull(currentPartIndex) ?: 0L
                    val segIdx = (posSec.toInt() / 360) + 1
                    if (cid > 0L && !danmakuCoordinator.isSegmentLoaded(segIdx)) {
                        ensureDanmakuSegmentLoaded(cid, segIdx)
                    }

                    if (authStorage.sponsorBlockEnabled && exo.isPlaying && sponsorSegments.isNotEmpty()) {
                        for (seg in sponsorSegments) {
                            if (posSec >= seg.startSec && posSec < seg.endSec - 0.5) {
                                val key = "${seg.startSec}-${seg.endSec}"
                                if (skippedSegmentKeys.add(key)) {
                                    exo.seekTo((seg.endSec * 1000.0).toLong())
                                    binding.danmakuView.onSeekTo(seg.endSec)
                                    showNotice("空降助手 · 已跳过 ${categoryToZh(seg.category)}")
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
        val partLabel = partTitles.getOrNull(currentPartIndex).orEmpty()
        val parts = mutableListOf<String>()
        if (isTvChannelMode) parts.add("随心看 #${BiliApp.tvChannelFeed.channelNumber()}")
        if (authorName.isNotBlank()) parts.add(authorName)
        if (partLabel.isNotBlank()) parts.add(partLabel)
        if (currentQualityLabel.isNotBlank()) parts.add(currentQualityLabel)
        parts.add("线路${cdnIndex + 1}")
        parts.add("${speedSteps[speedIndex]}x")
        parts.add(if (authStorage.danmakuEnabled) "弹幕开" else "弹幕关")
        binding.tvPlayerMeta.text = parts.joinToString("  ·  ")

        val qLabel = currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) }
        val speedStr = "${speedSteps[speedIndex]}x"
        val subShort = subtitleManager.activeTrack?.langDoc?.take(5)
            ?: if (subtitleManager.tracks.isNotEmpty()) "关" else "无"

        binding.btnPlayerQuality.text = "画质 · $qLabel"
        binding.btnPlayerSpeed.text = "倍速 · $speedStr"
        binding.btnPlayerDanmaku.text = if (authStorage.danmakuEnabled) "弹幕 · 开" else "弹幕 · 关"
        val tracks = currentStreamInfo?.audioTracks.orEmpty()
        if (tracks.size > 1) {
            val tName = tracks.getOrNull(activeAudioTrackIndex)?.label?.substringBefore(" ") ?: "默认"
            binding.btnPlayerAudioTrack.text = "音轨 · $tName"
            binding.btnPlayerAudioTrack.visibility = View.VISIBLE
        } else {
            binding.btnPlayerAudioTrack.text = "音轨 · 默认"
            binding.btnPlayerAudioTrack.visibility = View.VISIBLE
        }
        binding.btnPlayerBoost.text = when (boostLevelIndex) {
            1 -> "音量增强 · +6dB"
            2 -> "音量增强 · +12dB"
            else -> "音量增强 · 关"
        }
        binding.btnPlayerUpSpace.text = if (authorName.isNotBlank()) "UP 主空间 · ${authorName.take(7)}" else "UP 主空间"
        binding.btnPlayerSubtitle.text = "字幕 · $subShort"
        if (cids.size > 1) binding.btnPlayerNextPart.text = "选集 (${currentPartIndex + 1}/${cids.size})"
        binding.btnPlayerChapter.visibility = if (chapters.isNotEmpty()) View.VISIBLE else View.GONE
        if (chapters.isNotEmpty()) binding.btnPlayerChapter.text = "视频章节跳转 (${chapters.size}节)"

        // Sync bottom progress-bar quick pills
        binding.btnCtrlQuality.text = qLabel
        binding.btnCtrlSpeed.text = speedStr
        binding.btnCtrlEpisodes.visibility = if (cids.size > 1) View.VISIBLE else View.GONE
        if (cids.size > 1) binding.btnCtrlEpisodes.text = "选集 ${currentPartIndex + 1}/${cids.size}"
        binding.btnCtrlSubtitle.text = "字幕 · $subShort"
        binding.btnCtrlDanmaku.text = if (authStorage.danmakuEnabled) "弹幕 · 开" else "弹幕 · 关"
        val hasAb = abLoopStartMs >= 0L
        val hasSleep = sleepMode != 0
        binding.btnCtrlMore.text = when {
            hasAb && hasSleep -> "更多 · 循环/定时"
            hasAb -> "更多 · A-B"
            hasSleep -> "更多 · 定时"
            else -> "更多"
        }
    }

    internal fun updatePlayerBackgroundFocus() {
        val overlayOpen = binding.layoutQuickMenu.visibility == View.VISIBLE ||
            binding.layoutCommentSidebar.visibility == View.VISIBLE ||
            binding.layoutRelatedShelf.visibility == View.VISIBLE ||
            binding.layoutUpNextOverlay.visibility == View.VISIBLE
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




    internal fun resetTempFastForward() {
        pendingRightKeyPress = false
        if (isTempFastForward) {
            isTempFastForward = false
            applyPlaybackSpeed(speedSteps[speedIndex])
        }
    }






    internal val hideNoticeRunnable = Runnable {
        binding.tvSponsorNotice.animate()
            .alpha(0f)
            .setDuration(200L)
            .withEndAction { binding.tvSponsorNotice.visibility = View.GONE }
            .start()
    }
    internal val hideHudRunnable = Runnable { binding.layoutTopHud.visibility = View.GONE }
    internal val hideControllerRunnable = Runnable { if (!isFocusInCtrlQuickBar()) hideCustomController() }





    internal fun categoryToZh(category: String): String = when (category) {
        "sponsor" -> "植入广告"
        "selfpromo" -> "推广片段"
        "intro" -> "片头"
        "outro" -> "片尾"
        else -> category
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
        if (binding.layoutCommentSidebar.visibility == View.VISIBLE ||
            binding.layoutRelatedShelf.visibility == View.VISIBLE ||
            binding.layoutUpNextOverlay.visibility == View.VISIBLE
        ) {
            return super.onKeyDown(keyCode, event)
        }
        if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_MENU) {
                setQuickMenuVisible(false)
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && isFocusInCtrlQuickBar()) {
                    return super.onKeyDown(keyCode, event)
                }
                if (exo.isPlaying) {
                    exo.pause()
                    showCustomController()
                    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
                    binding.tvCtrlPlayState.text = "▶"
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
                    showCustomController()
                    binding.tvCtrlPlayState.text = "❚❚"
                    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
                    binding.layoutCustomController.postDelayed(hideControllerRunnable, 3600L)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isFocusInCtrlQuickBar()) return super.onKeyDown(keyCode, event)
                pendingRightKeyPress = true
                if ((event?.repeatCount ?: 0) >= 2) {
                    if (!isTempFastForward) {
                        isTempFastForward = true
                        applyPlaybackSpeed(2.0f, persist = false)
                        showNotice("2.0x 临时倍速（松手恢复）")
                    }
                } else {
                    event?.startTracking()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isFocusInCtrlQuickBar()) return super.onKeyDown(keyCode, event)
                val target = (exo.currentPosition - authStorage.seekStepSec * 1000L).coerceAtLeast(0L)
                exo.seekTo(target)
                binding.danmakuView.onSeekTo(target / 1000.0)
                showCustomController()
                showSeekPreview(target, "快退")
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                setQuickMenuVisible(true)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isFocusInCtrlQuickBar()) {
                    hideCustomController()
                    setQuickMenuVisible(true)
                } else if (isTvChannelMode) {
                    zapChannel(-1)
                } else {
                    setQuickMenuVisible(true)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isTvChannelMode) {
                    zapChannel(+1)
                } else if (isCustomControllerVisible()) {
                    if (isFocusInCtrlQuickBar()) {
                        hideCustomController()
                        binding.layoutTopHud.visibility = View.GONE
                        setRelatedShelfVisible(true)
                    } else {
                        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
                        binding.btnCtrlQuality.requestFocus()
                    }
                } else {
                    showCustomController()
                    binding.layoutTopHud.visibility = View.VISIBLE
                    hideTopHudDelayed()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    internal fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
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
                if (isFocusInCtrlQuickBar() || (isCustomControllerVisible() && player?.isPlaying == true)) {
                    hideCustomController()
                    binding.layoutTopHud.visibility = View.GONE
                    return
                }
                if (isAudioOnlyMode) {
                    toggleAudioOnlyMode(false)
                    return
                }
                if (isCustomControllerVisible()) {
                    hideCustomController()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs > 2000L) {
                    lastBackPressMs = now
                    showNotice("再按一次返回键退出播放")
                } else {
                    reportFinalProgress()
                    releasePlayerSilently()
                    finish()
                }
            }
        })
    }

    internal fun reportFinalProgress() {
        val posSec = (player?.currentPosition ?: 0L) / 1000L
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

    override fun onPause() {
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
            player?.play()
        }
    }

    override fun onStop() {
        super.onStop()
        resetTempFastForward()
        if (isFinishing) {
            releasePlayerSilently()
        } else {
            wasPlayingBeforeStop = player?.isPlaying == true
            reportFinalProgress()
            player?.pause()
        }
    }


    internal fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }


    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && pendingRightKeyPress) {
            pendingRightKeyPress = false
            if (isTempFastForward) {
                isTempFastForward = false
                val baseSpeed = speedSteps[speedIndex]
                applyPlaybackSpeed(baseSpeed)
                showNotice("已恢复 ${baseSpeed}x 播放")
            } else {
                val exo = player
                if (exo != null) {
                    val rawTarget = exo.currentPosition + authStorage.seekStepSec * 1000L
                    val target = if (exo.duration > 0L) rawTarget.coerceAtMost(exo.duration) else rawTarget
                    exo.seekTo(target)
                    binding.danmakuView.onSeekTo(target / 1000.0)
                    showCustomController()
                    showSeekPreview(target, "快进")
                }
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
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
        showNotice("云端续播 ${formatMs(targetMs)}")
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






    internal fun zapChannel(delta: Int) {
        val next = BiliApp.tvChannelFeed.step(delta)
        if (next == null) {
            if (delta < 0) {
                showNotice("已经是第一个频道了")
            } else {
                showNotice("正在加载更多推荐频道…")
                lifecycleScope.launch {
                    BiliApp.tvChannelFeed.ensureBufferAndPrefetch(biliApi, currentQn)
                    BiliApp.tvChannelFeed.step(+1)?.let { switchToChannelItem(it) }
                }
            }
            return
        }
        switchToChannelItem(next)
    }

    internal fun switchToChannelItem(item: com.bililitetv.model.VideoItem) {
        reportFinalProgress()
        bvid = item.bvid
        aid = item.aid
        upMid = item.upMid
        authorName = item.author
        currentCoverUrl = item.coverUrl
        binding.tvPlayerTitle.text = item.title
        if (item.coverUrl.isNotBlank()) showChannelBackdrop(item.coverUrl)
        binding.layoutTopHud.visibility = View.VISIBLE
        bvids = emptyArray()
        aids = longArrayOf()
        epIds = longArrayOf()
        val cachedCid = if (item.cid > 0L) item.cid else BiliApp.tvChannelFeed.getPrefetchedCid(item.bvid)
        cids = if (cachedCid > 0L) longArrayOf(cachedCid) else longArrayOf()
        partTitles = emptyArray()
        currentPartIndex = 0
        showNotice("随心看 #${BiliApp.tvChannelFeed.channelNumber()} · ${item.title.take(18)}")
        loadPart(0, resumeSec = 0)
    }





    override fun onDestroy() {
        binding.ivChannelBackdrop.animate().cancel()
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
        partSessionGen += 1L
        loadPartJob?.cancel()
        metaLoadJob?.cancel()
        onlineLoadJob?.cancel()
        videoshotLoadJob?.cancel()
        sponsorLoadJob?.cancel()
        relatedLoadJob?.cancel()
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





    internal fun switchToVideoInPlace(next: VideoItem) {
        bvid = next.bvid
        aid = next.aid
        upMid = next.upMid
        authorName = next.author
        currentCoverUrl = next.coverUrl
        binding.tvPlayerTitle.text = next.title
        bvids = emptyArray()
        aids = longArrayOf()
        epIds = longArrayOf()
        cids = if (next.cid > 0L) longArrayOf(next.cid) else longArrayOf()
        partTitles = emptyArray()
        currentPartIndex = 0
        loadPart(0, resumeSec = 0)
    }


}
