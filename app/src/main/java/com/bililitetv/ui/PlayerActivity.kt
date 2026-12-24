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

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private val sponsorBlockApi get() = BiliApp.sponsorBlockApi
    private lateinit var sidebarCommentAdapter: CommentAdapter

    private var player: ExoPlayer? = null
    private var bvid: String = ""
    private var aid: Long = 0L
    private var authorName: String = ""
    private var currentCoverUrl: String = ""
    private var wasPlayingBeforeStop: Boolean = false
    private var bvids: Array<String> = emptyArray()
    private var aids: LongArray = longArrayOf()
    private var epIds: LongArray = longArrayOf()
    private var cids: LongArray = longArrayOf()
    private var partTitles: Array<String> = emptyArray()
    private var currentPartIndex: Int = 0

    private var currentStreamInfo: PlayStreamInfo? = null
    private var cdnIndex = 0
    private var usingFallbackAudio = false
    private lateinit var videoshotPreviewer: VideoshotPreviewer
    private var upMid: Long = 0L
    private lateinit var subtitleManager: SubtitleManager
    private var chapters: List<VideoChapter> = emptyList()
    private var relatedVideos: List<VideoItem> = emptyList()
    private lateinit var miniRelatedAdapter: MiniRelatedAdapter
    // 0 = related, 1 = episodes, 2 = UP more videos
    private var shelfTabMode = 0
    private var upMoreVideos: List<VideoItem> = emptyList()
    private var upMoreVideosMid: Long = 0L
    private var activeAudioTrackIndex = 0
    private var upNextDismissedForCurrent = false
    private var lastUpNextSecShown = -1
    private var cloudDanmakuFilters: List<String> = emptyList()
    private var onlineWatchingText: String = ""
    private var showStatsOverlay = false
    private var isAudioOnlyMode = false
    private var isTempFastForward = false
    private var isTvChannelMode = false
    private var pendingSkipIntroSec = 0
    private var pendingCloudResumeMs = 0L
    private var commentSortMode = 3 // 3=热度, 2=最新
    private var sidebarCommentCursor = 0
    private var sidebarCommentsEnd = false
    private var sidebarCommentsLoading = false
    private var pendingRightKeyPress = false
    private var loadPartJob: Job? = null
    private var metaLoadJob: Job? = null
    private var onlineLoadJob: Job? = null
    private var videoshotLoadJob: Job? = null
    private var sponsorLoadJob: Job? = null
    private var danmakuLoadJob: Job? = null
    private var lastStatsUpdateMs = 0L

    private var seekPreviewJob: Job? = null
    private val hideSeekPreviewRunnable = Runnable { binding.layoutSeekPreview.visibility = View.GONE }
    private var sponsorSegments: List<SkipSegment> = emptyList()
    private val skippedSegmentKeys = HashSet<String>()
    private val loadedDanmakuSegs = HashSet<Int>()
    private val allLoadedDanmaku = mutableListOf<DanmakuItem>()
    private var availableQns: List<Int> = listOf(120, 116, 80, 64)
    private var currentQn: Int = 120
    private var currentQualityLabel: String = ""

    private val speedSteps = floatArrayOf(
        0.5f, 0.75f, 1.0f, 1.1f, 1.25f, 1.4f, 1.5f, 1.6f, 1.75f, 2.0f, 2.25f, 2.5f, 3.0f, 3.5f, 4.0f
    )
    private val quickSpeedPresets = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f, 4.0f)
    private var speedIndex = 2
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var boostLevelIndex = 0
    private val boostGainMb = intArrayOf(0, 600, 1200)
    private var tickJob: Job? = null
    private var heartbeatJob: Job? = null
    private var lastBackPressMs = 0L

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
        binding.tvPlayerClock.visibility = if (authStorage.showClockEnabled) View.VISIBLE else View.GONE
        binding.layoutCommentSidebar.alpha = authStorage.playerSidebarAlpha

        sidebarCommentAdapter = CommentAdapter(
            onCommentClick = { comment -> showSidebarSubReplies(comment) },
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

    private fun setupQuickMenu() {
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

    private fun showQualityPicker() {
        if (availableQns.isEmpty()) return
        val labels = availableQns.map { qn ->
            val mark = if (qn == currentQn) "✓ " else "   "
            "$mark${AuthStorage.qnToLabel(qn)}"
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择画质",
            items = labels,
            initialSelectedIndex = availableQns.indexOf(currentQn).coerceAtLeast(0)
        ) { which ->
            val targetQn = availableQns[which]
            if (targetQn != currentQn) {
                switchQualityInPlace(targetQn)
            }
        }
    }

    private fun switchQualityInPlace(targetQn: Int) {
        val cid = cids.getOrNull(currentPartIndex) ?: return
        val epId = epIds.getOrNull(currentPartIndex) ?: 0L
        val resumeMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
        val prevQn = currentQn
        currentQn = targetQn
        cdnIndex = 0
        usingFallbackAudio = false
        setQuickMenuVisible(false)
        binding.pbPlayerLoading.visibility = View.VISIBLE
        showNotice("正在切换画质: ${AuthStorage.qnToLabel(targetQn)}…")

        lifecycleScope.launch {
            runCatching {
                biliApi.fetchPlayStream(bvid, cid, targetQn, epId = epId)
            }.onSuccess { streamInfo ->
                currentStreamInfo = streamInfo
                activeAudioTrackIndex = streamInfo.activeAudioIndex
                currentQn = streamInfo.actualQn
                currentQualityLabel = streamInfo.qualityLabel
                if (streamInfo.availableQns.isNotEmpty()) availableQns = streamInfo.availableQns
                updateMenuLabels()
                startExoPlayback(streamInfo, resumeSec = 0, resumeMsOverride = resumeMs)
                val msg = if (streamInfo.actualQn == targetQn) {
                    "已切换: ${streamInfo.qualityLabel}"
                } else {
                    "当前账号/片源实际匹配: ${streamInfo.qualityLabel}"
                }
                showNotice(msg)
            }.onFailure { err ->
                currentQn = prevQn
                binding.pbPlayerLoading.visibility = View.GONE
                TvToast.show(this@PlayerActivity, "画质切换失败: ${err.message}", 2800L)
            }
        }
    }

    private fun showSpeedPicker() {
        val labels = speedSteps.map { s ->
            val mark = if (s == speedSteps[speedIndex]) "✓ " else "   "
            val suffix = if (s == 1.0f) " (正常)" else ""
            "$mark${s}x$suffix"
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择播放倍速",
            items = labels,
            initialSelectedIndex = speedIndex
        ) { which ->
            speedIndex = which
            val speed = speedSteps[speedIndex]
            applyPlaybackSpeed(speed)
            updateMenuLabels()
            showNotice("播放倍速: ${speed}x")
        }
    }

    private fun showEpisodePicker() {
        if (cids.size <= 1) return
        val labels = cids.indices.map { idx ->
            val mark = if (idx == currentPartIndex) "▶ " else "   "
            val name = partTitles.getOrNull(idx).orEmpty().ifBlank { "第 ${idx + 1} 集" }
            "$mark$name"
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选集 (${currentPartIndex + 1}/${cids.size})",
            items = labels,
            initialSelectedIndex = currentPartIndex
        ) { which ->
            if (which != currentPartIndex) {
                currentPartIndex = which
                binding.layoutQuickMenu.visibility = View.GONE
                binding.layoutTopHud.visibility = View.GONE
                loadPart(currentPartIndex, resumeSec = 0)
            }
        }
    }

    private fun initPlayer() {
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
        // Larger buffer prevents starvation/rebuffering when playing at 2.5x - 4.0x
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                30_000,   // minBufferMs
                120_000,  // maxBufferMs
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
            .build()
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
                if (isPlaying && boostLevelIndex > 0) applyLoudnessBoost()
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

    private fun handlePlaybackEnded() {
        hideUpNextOverlay()
        if (upNextDismissedForCurrent) return
        if (currentPartIndex + 1 < cids.size) {
            currentPartIndex += 1
            val nextTitle = partTitles.getOrNull(currentPartIndex).orEmpty()
            if (bvids.isNotEmpty() && nextTitle.isNotBlank()) {
                binding.tvPlayerTitle.text = nextTitle
            }
            showNotice("自动连播：${nextTitle.ifBlank { "下一 P" }.take(22)}")
            loadPart(currentPartIndex, resumeSec = 0)
            return
        }
        if (isTvChannelMode) {
            zapChannel(+1)
            return
        }
        if (authStorage.playEndMode == 0) {
            lifecycleScope.launch {
                val related = biliApi.fetchRelatedVideos(bvid)
                val next = related.firstOrNull() ?: return@launch
                showNotice("自动连播相关推荐：${next.title}")
                bvid = next.bvid
                aid = next.aid
                upMid = next.upMid
                authorName = next.author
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
    }

    private fun loadPart(partIdx: Int, resumeSec: Int) {
        binding.layoutPlayerLoading.visibility = View.VISIBLE
        binding.pbPlayerLoading.visibility = View.VISIBLE
        binding.tvPlayerStatus.text = "正在解析 4K/HDR 视频流…"
        loadPartJob?.cancel()
        metaLoadJob?.cancel()
        onlineLoadJob?.cancel()
        videoshotLoadJob?.cancel()
        sponsorLoadJob?.cancel()
        danmakuLoadJob?.cancel()
        skippedSegmentKeys.clear()
        loadedDanmakuSegs.clear()
        allLoadedDanmaku.clear()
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
        binding.tvCtrlChapter.visibility = View.GONE
        lifecycleScope.launch {
            val rel = runCatching { biliApi.fetchRelatedVideos(bvid) }.getOrDefault(emptyList())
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
                CrashLogger.logError("PLAYURL", "Resolve failed bvid=$bvid qn=$currentQn", err)
                binding.pbPlayerLoading.visibility = View.GONE
                binding.tvPlayerStatus.text = "解析失败: ${err.message}"
                TvToast.show(this@PlayerActivity, "解析失败: ${err.message}", 3200L)
            }
        }
    }

    private fun ensureDanmakuSegmentLoaded(cid: Long, segIndex: Int) {
        if (cid <= 0L || segIndex < 1 || !loadedDanmakuSegs.add(segIndex)) return
        danmakuLoadJob = lifecycleScope.launch {
            val segItems = DanmakuFilter.filterAndMerge(
                items = biliApi.fetchSegmentedDanmaku(aid, cid, segIndex),
                localKeywords = authStorage.getBlockedKeywordList(),
                cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudDanmakuFilters else emptyList(),
                blockColorful = authStorage.danmakuBlockColorful,
                mergeRepeats = authStorage.danmakuMergeRepeat
            )
            if (segItems.isNotEmpty()) {
                allLoadedDanmaku.addAll(segItems)
                allLoadedDanmaku.sortBy { it.timeSec }
                val posSec = (player?.currentPosition ?: 0L) / 1000.0
                if (loadedDanmakuSegs.size <= 1) {
                    binding.danmakuView.setDanmakuList(allLoadedDanmaku.toList())
                    if (posSec > 1.0) binding.danmakuView.onSeekTo(posSec)
                } else {
                    binding.danmakuView.updateDanmakuListKeepActive(allLoadedDanmaku.toList(), posSec)
                }
            }
        }
    }

    private fun startExoPlayback(streamInfo: PlayStreamInfo, resumeSec: Int, resumeMsOverride: Long = -1L) {
        val exo = player ?: return
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(
                mapOf(
                    "Referer" to BiliHttpClient.REFERER,
                    "User-Agent" to BiliHttpClient.USER_AGENT
                )
            )
            .setAllowCrossProtocolRedirects(true)

        val videoUrl = streamInfo.videoUrls.getOrElse(cdnIndex) { streamInfo.videoUrls.first() }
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

    private fun startMainLoop() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            while (isActive) {
                delay(16L)
                val exo = player ?: continue
                val posSec = exo.currentPosition / 1000.0
                binding.danmakuView.updatePlayback(posSec, exo.isPlaying)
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
                if (showStatsOverlay) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastStatsUpdateMs >= 1000L) {
                        lastStatsUpdateMs = nowMs
                        val totalCdn = currentStreamInfo?.videoUrls?.size ?: 1
                        binding.tvStatsOverlay.text = PlayerStatsFormatter.format(
                            exo, currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) },
                            cdnIndex, totalCdn, onlineWatchingText
                        )
                    }
                }

                // Dynamically pre-load next 6-minute Protobuf danmaku segment
                val cid = cids.getOrNull(currentPartIndex) ?: 0L
                val segIdx = (posSec.toInt() / 360) + 1
                if (cid > 0L && !loadedDanmakuSegs.contains(segIdx)) {
                    ensureDanmakuSegmentLoaded(cid, segIdx)
                }

                if (authStorage.sponsorBlockEnabled && exo.isPlaying && sponsorSegments.isNotEmpty()) {
                    for (seg in sponsorSegments) {
                        val key = "${seg.startSec}-${seg.endSec}"
                        if (posSec >= seg.startSec && posSec < seg.endSec - 0.5 && skippedSegmentKeys.add(key)) {
                            exo.seekTo((seg.endSec * 1000.0).toLong())
                            binding.danmakuView.onSeekTo(seg.endSec)
                            showNotice("空降助手 · 已跳过 ${categoryToZh(seg.category)}")
                            break
                        }
                    }
                }
            }
        }
    }

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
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

    private fun cycleSpeed() {
        val current = speedSteps[speedIndex]
        val presetIdx = quickSpeedPresets.indexOfFirst { it > current + 0.01f }
        val nextSpeed = if (presetIdx >= 0) quickSpeedPresets[presetIdx] else quickSpeedPresets.first()
        speedIndex = speedSteps.indexOfFirst { kotlin.math.abs(it - nextSpeed) < 0.01f }.coerceAtLeast(0)
        applyPlaybackSpeed(nextSpeed)
        updateMenuLabels()
        showNotice("播放倍速: ${nextSpeed}x")
    }

    private fun updateMenuLabels() {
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
    }

    private fun updatePlayerBackgroundFocus() {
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

    private fun showMorePlayerSettingsModal() {
        val cdnCount = currentStreamInfo?.videoUrls?.size ?: 1
        val items = listOf(
            "播完行为  ·  ${authStorage.playEndModeLabel()}",
            "自动跳过片头  ·  ${if (authStorage.skipIntroSec > 0) "${authStorage.skipIntroSec} 秒" else "关闭"}",
            "画面比例  ·  ${resizeModeLabel()}",
            "切换 CDN 线路  ·  当前线路 ${cdnIndex + 1}/$cdnCount",
            "空降助手（跳过广告）  ·  ${if (authStorage.sponsorBlockEnabled) "开启" else "关闭"}",
            "实时参数面板  ·  ${if (showStatsOverlay) "显示" else "隐藏"}"
        )
        TvDarkModal.showChoiceList(this, "更多播放设置", items) { which ->
            when (which) {
                0 -> {
                    authStorage.cyclePlayEndMode()
                    applyPlayEndMode()
                    showNotice("播完行为：${authStorage.playEndModeLabel()}")
                }
                1 -> {
                    val sec = authStorage.cycleSkipIntroSec()
                    showNotice(if (sec > 0) "已设自动跳过片头 ${sec} 秒" else "已关闭自动跳过片头")
                }
                2 -> {
                    authStorage.videoResizeMode = (authStorage.videoResizeMode + 1) % 3
                    applyResizeMode()
                    showNotice("画面比例：${resizeModeLabel()}")
                }
                3 -> {
                    val info = currentStreamInfo
                    if (info == null || info.videoUrls.size <= 1) {
                        showNotice("当前仅 1 条可用线路")
                    } else {
                        cdnIndex = (cdnIndex + 1) % info.videoUrls.size
                        val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                        showNotice("已切换到 CDN 线路 ${cdnIndex + 1}/${info.videoUrls.size}")
                        startExoPlayback(info, posSec)
                    }
                }
                4 -> {
                    authStorage.sponsorBlockEnabled = !authStorage.sponsorBlockEnabled
                    showNotice(if (authStorage.sponsorBlockEnabled) "空降助手已开启" else "空降助手已关闭")
                }
                5 -> {
                    showStatsOverlay = !showStatsOverlay
                    binding.tvStatsOverlay.visibility = if (showStatsOverlay) View.VISIBLE else View.GONE
                }
            }
            updateMenuLabels()
        }
    }

    private fun isFocusInCtrlQuickBar(): Boolean {
        val f = currentFocus ?: return false
        var p = f.parent
        while (p is View) {
            if (p.id == binding.layoutCtrlQuickBar.id) return true
            p = p.parent
        }
        return false
    }

    private fun setQuickMenuVisible(visible: Boolean) {
        binding.layoutQuickMenu.animate().cancel()
        if (visible) {
            hideCustomController()
            binding.layoutQuickMenu.visibility = View.VISIBLE
            binding.layoutQuickMenu.alpha = 0f
            binding.layoutQuickMenu.translationX = 48f
            binding.layoutQuickMenu.animate().alpha(1f).translationX(0f).setDuration(180L).start()
            binding.layoutTopHud.visibility = View.VISIBLE
            updatePlayerBackgroundFocus()
            binding.btnPlayerQuality.requestFocus()
        } else {
            binding.layoutTopHud.visibility = View.GONE
            if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
                binding.layoutQuickMenu.animate()
                    .alpha(0f)
                    .translationX(48f)
                    .setDuration(140L)
                    .withEndAction {
                        binding.layoutQuickMenu.visibility = View.GONE
                        binding.layoutQuickMenu.translationX = 0f
                        updatePlayerBackgroundFocus()
                    }
                    .start()
            } else {
                updatePlayerBackgroundFocus()
            }
        }
    }

    private fun setCommentSidebarVisible(visible: Boolean) {
        binding.layoutCommentSidebar.visibility = if (visible) View.VISIBLE else View.GONE
        updatePlayerBackgroundFocus()
        if (visible) hideCustomController()
    }

    private fun resetTempFastForward() {
        pendingRightKeyPress = false
        if (isTempFastForward) {
            isTempFastForward = false
            applyPlaybackSpeed(speedSteps[speedIndex])
        }
    }

    private fun toggleCommentSidebar() {
        val show = binding.layoutCommentSidebar.visibility != View.VISIBLE
        if (!show) {
            setCommentSidebarVisible(false)
            return
        }
        setQuickMenuVisible(false)
        setCommentSidebarVisible(true)
        loadPlayerSidebarComments(reset = true, closeIfEmpty = true)
    }

    private fun showSidebarSubReplies(comment: CommentItem) {
        if (aid <= 0L) return
        if (comment.images.isNotEmpty() && comment.replyCount <= 0) {
            ImagePreviewDialog.show(this, comment.images)
            return
        }
        CommentThreadDialog.show(this, biliApi, aid, comment)
    }

    private fun showSendDanmakuModal() {
        val cid = cids.getOrNull(currentPartIndex) ?: return
        val presets = listOf("哈哈哈", "666666", "前方高能", "太强了！", "自定义输入…")
        TvDarkModal.showChoiceList(this, "发送弹幕", presets) { which ->
            if (which == presets.lastIndex) {
                TvDarkModal.showTextInput(this, "输入弹幕内容", "", "说点什么吧…", "发送") { text ->
                    sendDanmakuNow(cid, text)
                }
            } else {
                sendDanmakuNow(cid, presets[which])
            }
        }
    }

    private fun sendDanmakuNow(cid: Long, text: String) {
        if (text.isBlank()) return
        val posMs = player?.currentPosition ?: 0L
        lifecycleScope.launch {
            val ok = biliApi.sendDanmaku(aid, cid, text, posMs)
            showNotice(if (ok) "弹幕已发送: $text" else "发送失败或未登录")
        }
    }

    private fun showNotice(text: String) {
        binding.tvSponsorNotice.text = text
        binding.tvSponsorNotice.animate().cancel()
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.tvSponsorNotice.visibility = View.VISIBLE
        binding.tvSponsorNotice.alpha = 0f
        binding.tvSponsorNotice.animate().alpha(1f).setDuration(160L).start()
        binding.tvSponsorNotice.postDelayed(hideNoticeRunnable, 2500L)
    }

    private val hideNoticeRunnable = Runnable {
        binding.tvSponsorNotice.animate()
            .alpha(0f)
            .setDuration(200L)
            .withEndAction { binding.tvSponsorNotice.visibility = View.GONE }
            .start()
    }
    private val hideHudRunnable = Runnable { binding.layoutTopHud.visibility = View.GONE }
    private val hideControllerRunnable = Runnable { hideCustomController() }

    private fun isCustomControllerVisible(): Boolean =
        binding.layoutCustomController.visibility == View.VISIBLE

    private fun showCustomController() {
        binding.pbMiniProgress.visibility = View.GONE
        updateCustomControllerProgress()
        binding.layoutCustomController.animate().cancel()
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        if (binding.layoutCustomController.visibility != View.VISIBLE) {
            binding.layoutCustomController.visibility = View.VISIBLE
            binding.layoutCustomController.alpha = 0f
            binding.layoutCustomController.animate().alpha(1f).setDuration(150L).start()
        } else {
            binding.layoutCustomController.alpha = 1f
        }
        if (player?.isPlaying != false) {
            binding.layoutCustomController.postDelayed(hideControllerRunnable, 3600L)
        }
    }

    private fun hideCustomController() {
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        if (binding.layoutCustomController.visibility != View.VISIBLE) return
        binding.layoutCustomController.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction { binding.layoutCustomController.visibility = View.GONE }
            .start()
    }

    private fun updateCustomControllerProgress() {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)
        val buf = exo.bufferedPosition.coerceAtLeast(0L)
        binding.tvCtrlPlayState.text = if (exo.isPlaying) "❚❚" else "▶"
        binding.tvCtrlCurrentTime.text = formatMs(pos)
        binding.tvCtrlDuration.text = formatMs(dur)
        if (dur > 0L) {
            val prog1000 = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            val buf1000 = ((buf * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.pbCtrlProgress.progress = prog1000
            binding.pbCtrlProgress.secondaryProgress = buf1000
            binding.pbMiniProgress.progress = prog1000
            binding.pbMiniProgress.secondaryProgress = buf1000
            binding.pbCtrlProgress.setSkipSegments(sponsorSegments, dur / 1000.0)
            if (authStorage.showOnlineWatchingEnabled && onlineWatchingText.isNotBlank()) {
                binding.tvCtrlOnline.text = "$onlineWatchingText 人正在看"
                binding.tvCtrlOnline.visibility = View.VISIBLE
            } else {
                binding.tvCtrlOnline.visibility = View.GONE
            }
            if (authStorage.showChapterMarkersEnabled && chapters.isNotEmpty()) {
                val durSec = (dur / 1000f).coerceAtLeast(1f)
                binding.pbCtrlProgress.setChapterFractions(chapters.map { it.fromSec / durSec })
                val posSec = (pos / 1000L).toInt()
                val curCh = chapters.lastOrNull { posSec >= it.fromSec }
                if (curCh != null) {
                    binding.tvCtrlChapter.text = curCh.title
                    binding.tvCtrlChapter.visibility = View.VISIBLE
                } else {
                    binding.tvCtrlChapter.visibility = View.GONE
                }
            } else {
                binding.pbCtrlProgress.setChapterFractions(emptyList())
                binding.tvCtrlChapter.visibility = View.GONE
            }
        } else {
            binding.pbCtrlProgress.progress = 0
            binding.pbCtrlProgress.secondaryProgress = 0
            binding.tvCtrlChapter.visibility = View.GONE
        }
    }

    private fun hideTopHudDelayed() {
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        binding.layoutTopHud.postDelayed(hideHudRunnable, 3500L)
    }

    private fun categoryToZh(category: String): String = when (category) {
        "sponsor" -> "植入广告"
        "selfpromo" -> "推广片段"
        "intro" -> "片头"
        "outro" -> "片尾"
        else -> category
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val exo = player ?: return super.onKeyDown(keyCode, event)
        if (isAudioOnlyMode) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
            ) {
                return super.onKeyDown(keyCode, event)
            }
            toggleAudioOnlyMode(false)
            return true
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
                if ((event?.repeatCount ?: 0) >= 1) {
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
                val target = (exo.currentPosition - 10_000L).coerceAtLeast(0L)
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

    private fun setupBackNavigation() {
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

    private fun reportFinalProgress() {
        val posSec = (player?.currentPosition ?: 0L) / 1000L
        val cid = cids.getOrNull(currentPartIndex) ?: 0L
        if (aid > 0L && cid > 0L && posSec > 3L) {
            val saveAid = aid
            BiliApp.appScope.launch { biliApi.reportHeartbeat(saveAid, cid, posSec) }
        }
    }

    private fun applyLoudnessBoost() {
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

    private fun releasePlayerSilently() {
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

    private fun showSeekPreview(targetMs: Long, actionLabel: String) {
        val label = "$actionLabel → ${formatMs(targetMs)}"
        binding.tvSeekTime.text = label
        binding.layoutSeekPreview.visibility = View.VISIBLE
        binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
        binding.layoutSeekPreview.postDelayed(hideSeekPreviewRunnable, 2200L)

        seekPreviewJob?.cancel()
        seekPreviewJob = lifecycleScope.launch {
            val bmp = videoshotPreviewer.getFrameAt((targetMs / 1000L).toInt())
            if (bmp != null) {
                binding.ivSeekThumb.visibility = View.VISIBLE
                binding.ivSeekThumb.setImageBitmap(bmp)
            } else {
                binding.ivSeekThumb.visibility = View.GONE
            }
        }
    }

    private fun formatMs(ms: Long): String {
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
                    val rawTarget = exo.currentPosition + 10_000L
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

    private fun applyPlaybackSpeed(speed: Float, persist: Boolean = true) {
        player?.playbackParameters = PlaybackParameters(speed, 1.0f)
        binding.danmakuView.playbackSpeed = speed
        if (persist && authStorage.rememberPlaybackSpeed) {
            authStorage.lastPlaybackSpeed = speed
        }
    }

    private fun applyCloudResumeNow(targetMs: Long) {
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

    private fun applyPlayEndMode() {
        player?.repeatMode = if (!isTvChannelMode && authStorage.playEndMode == 1) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    private fun applyResizeMode() {
        binding.playerView.resizeMode = when (authStorage.videoResizeMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }

    private fun resizeModeLabel(): String = when (authStorage.videoResizeMode) {
        1 -> "铺满裁切"
        2 -> "拉伸填充"
        else -> "原始比例"
    }

    private fun toggleAudioOnlyMode(enable: Boolean) {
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

    private fun showSubtitlePicker() {
        val tracks = subtitleManager.tracks
        if (tracks.isEmpty()) {
            showNotice("当前视频无可用 CC / AI 字幕")
            return
        }
        val labels = listOf("关闭字幕（仅当前视频）") + tracks.map {
            val tag = if (it.lang.startsWith("ai-", ignoreCase = true)) "[AI] " else "[CC] "
            "$tag${it.langDoc}"
        }
        val activeIdx = tracks.indexOfFirst { it.lang == subtitleManager.activeTrack?.lang }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择字幕（全局策略可在设置调整）",
            items = labels,
            initialSelectedIndex = if (activeIdx >= 0) activeIdx + 1 else 0
        ) { which ->
            if (which == 0) {
                subtitleManager.clearActiveTrack()
                binding.tvSubtitle.visibility = View.GONE
                updateMenuLabels()
                showNotice("已关闭当前视频字幕")
            } else {
                val track = tracks[which - 1]
                lifecycleScope.launch {
                    val ok = subtitleManager.selectTrack(track)
                    updateMenuLabels()
                    showNotice(if (ok) "已切换字幕: ${track.langDoc}" else "字幕加载失败")
                }
            }
        }
    }

    private fun showChapterPicker() {
        if (chapters.isEmpty()) return
        val labels = chapters.map { "${formatMs(it.fromSec * 1000L)}  ${it.title}" }
        TvDarkModal.showChoiceList(
            context = this,
            title = "视频章节跳转",
            items = labels
        ) { which ->
            val ch = chapters[which]
            val targetMs = ch.fromSec * 1000L
            player?.seekTo(targetMs)
            binding.danmakuView.onSeekTo(ch.fromSec.toDouble())
            binding.layoutQuickMenu.visibility = View.GONE
            binding.layoutTopHud.visibility = View.GONE
            showNotice("已跳转章节: ${ch.title}")
        }
    }

    private suspend fun ensureAid(): Long {
        if (aid > 0L) return aid
        if (bvid.isBlank()) return 0L
        val detail = runCatching { biliApi.fetchVideoDetail(bvid) }.getOrNull() ?: return 0L
        if (detail.aid > 0L) aid = detail.aid
        if (upMid <= 0L && detail.upMid > 0L) upMid = detail.upMid
        return aid
    }

    private fun showInteractModal() {
        val actions = listOf("点赞", "🪙 投币 (1枚)", "⚡ 一键三连", "⭐ 收藏到收藏夹", "⏱️ 加入稍后再看", "👤 进入 UP 主空间")
        TvDarkModal.showChoiceList(
            context = this,
            title = "互动与 UP 主",
            items = actions
        ) { which ->
            when (which) {
                0 -> lifecycleScope.launch {
                    val targetAid = ensureAid()
                    showNotice(if (targetAid > 0L && biliApi.likeVideo(targetAid)) "点赞成功" else "点赞失败或未登录")
                }
                1 -> lifecycleScope.launch {
                    val targetAid = ensureAid()
                    showNotice(if (targetAid > 0L && biliApi.coinVideo(targetAid, 1)) "投币成功" else "投币失败或已投满")
                }
                2 -> lifecycleScope.launch {
                    val targetAid = ensureAid()
                    showNotice(if (targetAid > 0L && biliApi.tripleVideo(targetAid)) "⚡ 一键三连成功！" else "三连失败或未登录")
                }
                3 -> lifecycleScope.launch {
                    val targetAid = ensureAid()
                    val folders = runCatching { biliApi.fetchFavFolders() }.getOrDefault(emptyList())
                    if (targetAid <= 0L || folders.isEmpty()) {
                        showNotice("请先登录或创建收藏夹")
                        return@launch
                    }
                    TvDarkModal.showChoiceList(
                        context = this@PlayerActivity,
                        title = "选择收藏夹",
                        items = folders.map { "${it.title} (${it.mediaCount})" }
                    ) { idx ->
                        lifecycleScope.launch {
                            val ok = biliApi.addVideoToFavFolder(targetAid, folders[idx].id)
                            showNotice(if (ok) "已收藏到「${folders[idx].title}」" else "收藏失败")
                        }
                    }
                }
                4 -> lifecycleScope.launch {
                    val targetAid = ensureAid()
                    showNotice(if (targetAid > 0L && biliApi.addToView(targetAid)) "已加入稍后再看" else "加入失败或未登录")
                }
                5 -> {
                    if (upMid <= 0L) {
                        showNotice("未获取到 UP 主信息")
                    } else {
                        player?.pause()
                        binding.layoutQuickMenu.visibility = View.GONE
                        binding.layoutTopHud.visibility = View.GONE
                        startActivity(
                            Intent(this, SpaceActivity::class.java).apply {
                                putExtra(SpaceActivity.EXTRA_MID, upMid)
                                putExtra(SpaceActivity.EXTRA_NAME, authorName)
                            }
                        )
                    }
                }
            }
        }
    }


    private fun zapChannel(delta: Int) {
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

    private fun switchToChannelItem(item: com.bililitetv.model.VideoItem) {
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


    private fun loadPlayerSidebarComments(reset: Boolean = true, closeIfEmpty: Boolean = false) {
        if (sidebarCommentsLoading || (!reset && sidebarCommentsEnd)) return
        sidebarCommentsLoading = true
        if (reset) {
            sidebarCommentCursor = 0
            sidebarCommentsEnd = false
        }
        lifecycleScope.launch {
            val targetAid = ensureAid()
            val res = if (targetAid > 0L) {
                runCatching { biliApi.fetchCommentsPage(targetAid, sidebarCommentCursor, sortMode = commentSortMode) }
                    .getOrNull()
            } else null
            sidebarCommentsLoading = false
            val items = res?.items.orEmpty()
            if (res != null) {
                sidebarCommentCursor = res.nextCursor
                sidebarCommentsEnd = res.isEnd || items.isEmpty()
            } else {
                sidebarCommentsEnd = true
            }
            if (reset) {
                sidebarCommentAdapter.submit(items)
                if (items.isNotEmpty()) {
                    binding.rvPlayerComments.post {
                        binding.rvPlayerComments.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.rvPlayerComments.requestFocus()
                    }
                } else {
                    if (closeIfEmpty) setCommentSidebarVisible(false)
                    showNotice("暂无评论或评论区已关闭")
                }
            } else if (items.isNotEmpty()) {
                sidebarCommentAdapter.append(items)
            }
        }
    }

    private fun showChannelBackdrop(coverUrl: String) {
        binding.ivChannelBackdrop.animate().cancel()
        binding.ivChannelBackdrop.alpha = 1f
        binding.ivChannelBackdrop.visibility = View.VISIBLE
        binding.ivChannelBackdrop.load(coverUrl) { crossfade(false) }
    }

    private fun hideChannelBackdrop() {
        if (binding.ivChannelBackdrop.visibility != View.VISIBLE) return
        binding.ivChannelBackdrop.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction { binding.ivChannelBackdrop.visibility = View.GONE }
            .start()
    }

    override fun onDestroy() {
        binding.ivChannelBackdrop.animate().cancel()
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
        loadPartJob?.cancel()
        metaLoadJob?.cancel()
        onlineLoadJob?.cancel()
        videoshotLoadJob?.cancel()
        sponsorLoadJob?.cancel()
        danmakuLoadJob?.cancel()
        seekPreviewJob?.cancel()
        videoshotPreviewer.release()
        tickJob?.cancel()
        heartbeatJob?.cancel()
        releasePlayerSilently()
        super.onDestroy()
    }

    private fun applyDanmakuStyleFromPrefs() {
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

    private fun showAudioTrackPicker() {
        val info = currentStreamInfo ?: return
        val tracks = info.audioTracks
        if (tracks.size <= 1) {
            TvToast.show(this, "当前视频仅有一条标准音轨")
            return
        }
        val labels = tracks.mapIndexed { idx, t ->
            val mark = if (idx == activeAudioTrackIndex) "✓ " else "   "
            "$mark${t.label}"
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择音轨",
            items = labels,
            initialSelectedIndex = activeAudioTrackIndex.coerceIn(0, tracks.lastIndex)
        ) { which ->
            if (which != activeAudioTrackIndex) {
                activeAudioTrackIndex = which
                usingFallbackAudio = false
                val resumeMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                setQuickMenuVisible(false)
                updateMenuLabels()
                startExoPlayback(info, resumeSec = 0, resumeMsOverride = resumeMs)
                showNotice("已切换音轨: ${tracks[which].label}")
            }
        }
    }

    private fun showDanmakuSettingsModal() {
        val speedText = when {
            authStorage.danmakuSpeedFactor < 0.85f -> "慢速 (0.7x)"
            authStorage.danmakuSpeedFactor < 1.15f -> "正常 (1.0x)"
            authStorage.danmakuSpeedFactor < 1.45f -> "较快 (1.3x)"
            else -> "极速 (1.6x)"
        }
        val strokeText = when {
            authStorage.danmakuStrokeWidth < 2.2f -> "细"
            authStorage.danmakuStrokeWidth < 3.8f -> "标准"
            else -> "粗"
        }
        val spacingText = when {
            authStorage.danmakuLineSpacing < 1.24f -> "紧凑"
            authStorage.danmakuLineSpacing < 1.44f -> "标准"
            else -> "宽松"
        }
        val items = listOf(
            "弹幕开关：${if (authStorage.danmakuEnabled) "开启" else "关闭"}",
            "弹幕字号：${authStorage.danmakuTextSizeSp.toInt()} sp",
            "弹幕不透明度：${(authStorage.danmakuAlpha * 100).toInt()}%",
            "显示区域：前 ${(authStorage.danmakuAreaRatio * 100).toInt()}% 屏幕",
            "滚动速度：$speedText",
            "同屏密度上限：${authStorage.danmakuMaxCount} 条",
            "描边粗细：$strokeText",
            "字体加粗：${if (authStorage.danmakuBold) "开启" else "关闭"}",
            "行间距：$spacingText",
            "屏蔽顶部固定弹幕：${if (authStorage.danmakuBlockTop) "已屏蔽" else "显示"}",
            "屏蔽底部固定弹幕：${if (authStorage.danmakuBlockBottom) "已屏蔽" else "显示"}",
            "屏蔽滚动弹幕：${if (authStorage.danmakuBlockScroll) "已屏蔽" else "显示"}"
        )
        TvDarkModal.showChoiceList(
            context = this,
            title = "弹幕详细设置（即时生效）",
            items = items,
            initialSelectedIndex = 0
        ) { which ->
            when (which) {
                0 -> {
                    authStorage.danmakuEnabled = !authStorage.danmakuEnabled
                    binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
                }
                1 -> authStorage.danmakuTextSizeSp = when (authStorage.danmakuTextSizeSp.toInt()) {
                    18 -> 20f; 20 -> 24f; 24 -> 28f; else -> 18f
                }
                2 -> authStorage.danmakuAlpha = when {
                    authStorage.danmakuAlpha < 0.65f -> 0.85f
                    authStorage.danmakuAlpha < 0.95f -> 1.0f
                    else -> 0.55f
                }
                3 -> authStorage.danmakuAreaRatio = when {
                    authStorage.danmakuAreaRatio < 0.4f -> 0.5f
                    authStorage.danmakuAreaRatio < 0.7f -> 0.75f
                    authStorage.danmakuAreaRatio < 0.95f -> 1.0f
                    else -> 0.3f
                }
                4 -> authStorage.danmakuSpeedFactor = when {
                    authStorage.danmakuSpeedFactor < 0.85f -> 1.0f
                    authStorage.danmakuSpeedFactor < 1.15f -> 1.3f
                    authStorage.danmakuSpeedFactor < 1.45f -> 1.6f
                    else -> 0.7f
                }
                5 -> authStorage.danmakuMaxCount = when (authStorage.danmakuMaxCount) {
                    15 -> 30; 30 -> 45; 45 -> 80; else -> 15
                }
                6 -> authStorage.danmakuStrokeWidth = when {
                    authStorage.danmakuStrokeWidth < 2.2f -> 3.0f
                    authStorage.danmakuStrokeWidth < 3.8f -> 4.5f
                    else -> 1.5f
                }
                7 -> authStorage.danmakuBold = !authStorage.danmakuBold
                8 -> authStorage.danmakuLineSpacing = when {
                    authStorage.danmakuLineSpacing < 1.24f -> 1.32f
                    authStorage.danmakuLineSpacing < 1.44f -> 1.55f
                    else -> 1.15f
                }
                9 -> authStorage.danmakuBlockTop = !authStorage.danmakuBlockTop
                10 -> authStorage.danmakuBlockBottom = !authStorage.danmakuBlockBottom
                11 -> authStorage.danmakuBlockScroll = !authStorage.danmakuBlockScroll
            }
            applyDanmakuStyleFromPrefs()
            updateMenuLabels()
            showDanmakuSettingsModal()
        }
    }

    private fun setRelatedShelfVisible(visible: Boolean) {
        if (visible) binding.pbMiniProgress.visibility = View.GONE
        binding.layoutRelatedShelf.visibility = if (visible) View.VISIBLE else View.GONE
        binding.btnShelfTabEpisodes.visibility = if (cids.size > 1) View.VISIBLE else View.GONE
        binding.btnShelfTabUpVideos.visibility = if (upMid > 0L) View.VISIBLE else View.GONE
        if (visible) {
            if (shelfTabMode == 1 && cids.size <= 1) shelfTabMode = 0
            if (shelfTabMode == 2 && upMid <= 0L) shelfTabMode = 0
            refreshRelatedShelfContent()
            binding.rvPlayerRelated.post {
                binding.rvPlayerRelated.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: binding.btnShelfTabRelated.requestFocus()
            }
        }
        updatePlayerBackgroundFocus()
    }

    private fun refreshRelatedShelfContent() {
        binding.btnShelfTabRelated.isSelected = shelfTabMode == 0
        binding.btnShelfTabEpisodes.isSelected = shelfTabMode == 1
        binding.btnShelfTabUpVideos.isSelected = shelfTabMode == 2
        when {
            shelfTabMode == 1 && cids.size > 1 -> {
                val cover = currentCoverUrl
                val epItems = cids.mapIndexed { idx, cidVal ->
                    val prefix = if (idx == currentPartIndex) "播放中 · " else "P${idx + 1} · "
                    VideoItem(
                        bvid = bvids.getOrNull(idx) ?: bvid,
                        aid = aids.getOrNull(idx) ?: aid,
                        cid = cidVal,
                        title = "$prefix${partTitles.getOrNull(idx).orEmpty().ifBlank { "第 ${idx + 1} 集" }}",
                        coverUrl = cover,
                        author = authorName,
                        durationSec = 0,
                        viewCount = 0L
                    )
                }
                miniRelatedAdapter.submit(epItems)
            }
            shelfTabMode == 2 -> {
                miniRelatedAdapter.submit(upMoreVideos)
            }
            else -> {
                miniRelatedAdapter.submit(relatedVideos)
            }
        }
    }

    private fun switchToVideoInPlace(next: VideoItem) {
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

    private fun updateUpNextCountdown(exo: ExoPlayer) {
        if (!authStorage.upNextCountdownEnabled || upNextDismissedForCurrent || isAudioOnlyMode) return
        if (authStorage.playEndMode != 0 && currentPartIndex + 1 >= cids.size) return
        val dur = exo.duration
        if (dur <= 15_000L || !exo.isPlaying) return
        val remSec = ((dur - exo.currentPosition) / 1000L).toInt()
        if (remSec in 1..5) {
            if (remSec == lastUpNextSecShown) return
            lastUpNextSecShown = remSec
            val nextTitle: String
            val nextCover: String
            if (currentPartIndex + 1 < cids.size) {
                nextTitle = partTitles.getOrNull(currentPartIndex + 1).orEmpty().ifBlank { "下一 P (P${currentPartIndex + 2})" }
                nextCover = currentCoverUrl
            } else {
                val rel = relatedVideos.firstOrNull() ?: return
                nextTitle = rel.title
                nextCover = rel.coverUrl
            }
            binding.tvUpNextCountdown.text = "${remSec} 秒后自动连播"
            binding.tvUpNextTitle.text = nextTitle
            if (binding.layoutUpNextOverlay.visibility != View.VISIBLE) {
                if (nextCover.isNotBlank()) binding.ivUpNextCover.load(nextCover)
                binding.layoutUpNextOverlay.visibility = View.VISIBLE
                binding.btnUpNextNow.requestFocus()
            }
        } else if (binding.layoutUpNextOverlay.visibility == View.VISIBLE && remSec > 6) {
            hideUpNextOverlay()
        }
    }

    private fun hideUpNextOverlay() {
        lastUpNextSecShown = -1
        if (binding.layoutUpNextOverlay.visibility == View.VISIBLE) {
            binding.layoutUpNextOverlay.visibility = View.GONE
        }
    }
}
