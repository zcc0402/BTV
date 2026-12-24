package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import coil.load
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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

        if (bvid.isBlank()) {
            finish()
            return
        }

        binding.tvPlayerTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val initCover = intent.getStringExtra(EXTRA_COVER).orEmpty()
        if (isTvChannelMode && initCover.isNotBlank()) showChannelBackdrop(initCover)
        binding.danmakuView.configureStyle(
            authStorage.danmakuTextSizeSp,
            authStorage.danmakuAlpha,
            authStorage.danmakuAreaRatio
        )
        binding.danmakuView.isDanmakuVisible = authStorage.danmakuEnabled
        binding.layoutCommentSidebar.alpha = authStorage.playerSidebarAlpha

        sidebarCommentAdapter = CommentAdapter(
            onCommentClick = { comment -> showSidebarSubReplies(comment) },
            onNearEnd = { loadPlayerSidebarComments(reset = false) }
        )
        binding.rvPlayerComments.layoutManager = LinearLayoutManager(this)
        binding.rvPlayerComments.adapter = sidebarCommentAdapter

        setupQuickMenu()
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
        binding.btnPlayerInteract.setOnClickListener { showInteractModal() }
        binding.btnPlayerNextPart.setOnClickListener { showEpisodePicker() }
        binding.btnPlayerMore.setOnClickListener { showMoreToolsModal() }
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
                currentQn = targetQn
                val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                showNotice("切换画质: ${AuthStorage.qnToLabel(targetQn)}")
                loadPart(currentPartIndex, resumeSec = posSec)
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

    private fun showMoreToolsModal() {
        val cdnCount = currentStreamInfo?.videoUrls?.size ?: 1
        val items = buildList {
            if (chapters.isNotEmpty()) add("📑 视频章节跳转 (${chapters.size}节)")
            add("💬 查看评论区")
            add("✍️ 发送弹幕")
            add("🔁 播完行为：${authStorage.playEndModeLabel()}")
            add("⏭ 自动跳过片头：${if (authStorage.skipIntroSec > 0) "${authStorage.skipIntroSec}秒" else "关闭"}")
            add("🖼️ 画面比例：${resizeModeLabel()}")
            add("🌐 切换 CDN 线路 (${cdnIndex + 1}/$cdnCount)")
            add("✈️ 空降助手：${if (authStorage.sponsorBlockEnabled) "开启" else "关闭"}")
            add("📊 实时参数浮层：${if (showStatsOverlay) "开启" else "关闭"}")
            add("🎧 纯音频息屏听音")
            add("📄 查看视频详情页")
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "更多播放控制",
            items = items
        ) { which ->
            val chosen = items[which]
            when {
                chosen.startsWith("📑") -> showChapterPicker()
                chosen.startsWith("💬") -> {
                    binding.layoutQuickMenu.visibility = View.GONE
                    toggleCommentSidebar()
                }
                chosen.startsWith("✍️") -> showSendDanmakuModal()
                chosen.startsWith("🔁") -> {
                    authStorage.cyclePlayEndMode()
                    applyPlayEndMode()
                    showNotice("播完行为: ${authStorage.playEndModeLabel()}")
                }
                chosen.startsWith("⏭") -> {
                    val sec = authStorage.cycleSkipIntroSec()
                    showNotice(if (sec > 0) "已设自动跳过片头 ${sec} 秒" else "已关闭自动跳过片头")
                }
                chosen.startsWith("🖼️") -> {
                    authStorage.videoResizeMode = (authStorage.videoResizeMode + 1) % 3
                    applyResizeMode()
                    showNotice("画面比例: ${resizeModeLabel()}")
                }
                chosen.startsWith("🌐") -> {
                    val info = currentStreamInfo ?: return@showChoiceList
                    if (info.videoUrls.size <= 1) {
                        showNotice("当前仅 1 条可用线路")
                    } else {
                        cdnIndex = (cdnIndex + 1) % info.videoUrls.size
                        val posSec = ((player?.currentPosition ?: 0L) / 1000L).toInt()
                        showNotice("已切换到 CDN 线路 ${cdnIndex + 1}/${info.videoUrls.size}")
                        updateMenuLabels()
                        startExoPlayback(info, posSec)
                    }
                }
                chosen.startsWith("✈️") -> {
                    authStorage.sponsorBlockEnabled = !authStorage.sponsorBlockEnabled
                    showNotice(if (authStorage.sponsorBlockEnabled) "空降助手已开启" else "空降助手已关闭")
                }
                chosen.startsWith("📊") -> {
                    showStatsOverlay = !showStatsOverlay
                    binding.tvStatsOverlay.visibility = if (showStatsOverlay) View.VISIBLE else View.GONE
                }
                chosen.startsWith("🎧") -> {
                    binding.layoutQuickMenu.visibility = View.GONE
                    binding.layoutTopHud.visibility = View.GONE
                    toggleAudioOnlyMode(true)
                }
                chosen.startsWith("📄") -> {
                    binding.layoutQuickMenu.visibility = View.GONE
                    binding.layoutTopHud.visibility = View.GONE
                    startActivity(
                        Intent(this, DetailActivity::class.java).apply {
                            putExtra(DetailActivity.EXTRA_BVID, bvid)
                            putExtra(DetailActivity.EXTRA_TITLE, binding.tvPlayerTitle.text.toString())
                            putExtra(DetailActivity.EXTRA_AUTHOR, authorName)
                        }
                    )
                }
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
        val exo = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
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
                            showNotice("⏭ 已自动跳过片头 ${skipSec}s")
                        }
                    }
                } else if (playbackState == Player.STATE_ENDED) {
                    handlePlaybackEnded()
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
                } else {
                    Toast.makeText(this@PlayerActivity, "播放出错: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
        })
        player = exo
        binding.playerView.player = exo
        startMainLoop()
        startHeartbeatLoop()
    }

    private fun handlePlaybackEnded() {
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
                    if (authStorage.subtitleAutoEnabled) {
                        subtitleManager.pickPreferredTrack()?.let { subtitleManager.selectTrack(it) }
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
                if (upMid <= 0L) {
                    lifecycleScope.launch {
                        runCatching { biliApi.fetchVideoDetail(bvid) }.onSuccess { d ->
                            if (upMid <= 0L) upMid = d.upMid
                            if (aid <= 0L) aid = d.aid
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
                Toast.makeText(this@PlayerActivity, "解析失败: ${err.message}", Toast.LENGTH_LONG).show()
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

    private fun startExoPlayback(streamInfo: PlayStreamInfo, resumeSec: Int) {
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

        val activeAudioList = if (usingFallbackAudio && streamInfo.fallbackAudioUrls.isNotEmpty()) streamInfo.fallbackAudioUrls else streamInfo.audioUrls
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
        if (resumeSec > 3) {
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
        if (isTvChannelMode) parts.add("📺 随心看 #${BiliApp.tvChannelFeed.channelNumber()}")
        if (authorName.isNotBlank()) parts.add(authorName)
        if (partLabel.isNotBlank()) parts.add(partLabel)
        if (onlineWatchingText.isNotBlank()) parts.add("$onlineWatchingText 人在看")
        if (currentQualityLabel.isNotBlank()) parts.add(currentQualityLabel)
        parts.add("线路${cdnIndex + 1}")
        parts.add("${speedSteps[speedIndex]}x")
        parts.add(if (authStorage.danmakuEnabled) "弹幕开" else "弹幕关")
        binding.tvPlayerMeta.text = parts.joinToString("  ·  ")

        binding.btnPlayerQuality.text = currentQualityLabel.ifBlank { AuthStorage.qnToLabel(currentQn) }
        binding.btnPlayerSpeed.text = "${speedSteps[speedIndex]}x"
        binding.btnPlayerDanmaku.text = if (authStorage.danmakuEnabled) "弹幕: 开" else "弹幕: 关"
        binding.btnPlayerSubtitle.text = subtitleManager.activeTrack?.let {
            "字幕: ${it.langDoc.take(6)}"
        } ?: if (subtitleManager.tracks.isNotEmpty()) "字幕: 关" else "无字幕"
        if (cids.size > 1) binding.btnPlayerNextPart.text = "选集 ${currentPartIndex + 1}/${cids.size}"
    }

    private fun updatePlayerBackgroundFocus() {
        val overlayOpen = binding.layoutQuickMenu.visibility == View.VISIBLE ||
            binding.layoutCommentSidebar.visibility == View.VISIBLE
        binding.playerView.descendantFocusability = if (overlayOpen) {
            ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } else {
            ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
    }

    private fun setQuickMenuVisible(visible: Boolean) {
        binding.layoutQuickMenu.visibility = if (visible) View.VISIBLE else View.GONE
        binding.layoutTopHud.visibility = if (visible) View.VISIBLE else View.GONE
        updatePlayerBackgroundFocus()
        if (visible) {
            binding.playerView.hideController()
            binding.btnPlayerQuality.requestFocus()
        }
    }

    private fun setCommentSidebarVisible(visible: Boolean) {
        binding.layoutCommentSidebar.visibility = if (visible) View.VISIBLE else View.GONE
        updatePlayerBackgroundFocus()
        if (visible) binding.playerView.hideController()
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
        if (comment.images.isNotEmpty()) {
            if (comment.replyCount <= 0) {
                ImagePreviewDialog.show(this, comment.images)
                return
            }
            TvDarkModal.showChoiceList(
                context = this,
                title = "评论操作",
                items = listOf("🖼 查看评论图片 (${comment.images.size}张)", "💬 查看楼中楼回复 (${comment.replyCount}条)")
            ) { which ->
                if (which == 0) ImagePreviewDialog.show(this, comment.images)
                else openSidebarSubRepliesModal(comment)
            }
            return
        }
        openSidebarSubRepliesModal(comment)
    }

    private fun openSidebarSubRepliesModal(comment: CommentItem) {
        lifecycleScope.launch {
            val subs = if (comment.replyCount > 0) biliApi.fetchSubReplies(aid, comment.rpid) else emptyList()
            val msg = buildString {
                appendLine("${comment.author}：")
                appendLine(comment.content)
                if (subs.isNotEmpty()) {
                    appendLine()
                    appendLine("—— 楼中楼 ——")
                    subs.forEach {
                        appendLine()
                        appendLine("${it.author}：${it.content}")
                    }
                }
            }
            TvDarkModal.showMessage(this@PlayerActivity, "评论详情", msg, "点赞此评论") {
                lifecycleScope.launch {
                    val ok = biliApi.likeComment(aid, comment.rpid)
                    showNotice(if (ok) "评论已点赞" else "请先登录")
                }
            }
        }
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
        binding.tvSponsorNotice.visibility = View.VISIBLE
        binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
        binding.tvSponsorNotice.postDelayed(hideNoticeRunnable, 2800L)
    }

    private val hideNoticeRunnable = Runnable { binding.tvSponsorNotice.visibility = View.GONE }
    private val hideHudRunnable = Runnable { binding.layoutTopHud.visibility = View.GONE }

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
        if (binding.layoutCommentSidebar.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                setCommentSidebarVisible(false)
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK ||
                keyCode == KeyEvent.KEYCODE_MENU ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            ) {
                setQuickMenuVisible(false)
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (exo.isPlaying) exo.pause() else exo.play()
                binding.playerView.showController()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                pendingRightKeyPress = true
                if ((event?.repeatCount ?: 0) >= 1) {
                    if (!isTempFastForward) {
                        isTempFastForward = true
                        applyPlaybackSpeed(2.0f)
                        showNotice("⏩ 2.0x 临时倍速（松手恢复）")
                    }
                } else {
                    event?.startTracking()
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val target = (exo.currentPosition - 10_000L).coerceAtLeast(0L)
                exo.seekTo(target)
                binding.danmakuView.onSeekTo(target / 1000.0)
                binding.playerView.showController()
                showSeekPreview(target, "快退")
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                setQuickMenuVisible(true)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isTvChannelMode) zapChannel(-1) else setQuickMenuVisible(true)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isTvChannelMode) zapChannel(+1) else cycleSpeed()
                true
            }
            KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (isTvChannelMode) { zapChannel(+1); true } else super.onKeyDown(keyCode, event)
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (isTvChannelMode) { zapChannel(-1); true } else super.onKeyDown(keyCode, event)
            }
            KeyEvent.KEYCODE_BACK -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs > 2000L) {
                    lastBackPressMs = now
                    showNotice("再按一次返回键退出播放")
                    true
                } else {
                    super.onKeyDown(keyCode, event)
                }
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onStop() {
        super.onStop()
        resetTempFastForward()
        val posSec = (player?.currentPosition ?: 0L) / 1000L
        val cid = cids.getOrNull(currentPartIndex) ?: 0L
        if (aid > 0L && cid > 0L && posSec > 3L) {
            val saveAid = aid
            BiliApp.appScope.launch { biliApi.reportHeartbeat(saveAid, cid, posSec) }
        }
        player?.pause()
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
                    binding.playerView.showController()
                    showSeekPreview(target, "快进")
                }
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun applyPlaybackSpeed(speed: Float) {
        player?.playbackParameters = PlaybackParameters(speed, 1.0f)
        binding.danmakuView.playbackSpeed = speed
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
        showNotice("☁️ 云端续播 ${formatMs(targetMs)}")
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
        val labels = listOf("关闭字幕") + tracks.map { it.langDoc }
        val activeIdx = tracks.indexOfFirst { it.lang == subtitleManager.activeTrack?.lang }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择字幕",
            items = labels,
            initialSelectedIndex = if (activeIdx >= 0) activeIdx + 1 else 0
        ) { which ->
            if (which == 0) {
                authStorage.subtitleEnabled = false
                subtitleManager.clearActiveTrack()
                binding.tvSubtitle.visibility = View.GONE
                updateMenuLabels()
                showNotice("已关闭字幕")
            } else {
                authStorage.subtitleEnabled = true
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
        val actions = listOf("👍 点赞", "🪙 投币 (1枚)", "⚡ 一键三连", "⭐ 收藏到收藏夹", "⏱️ 加入稍后再看", "👤 进入 UP 主空间")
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
        bvid = item.bvid
        aid = item.aid
        upMid = item.upMid
        authorName = item.author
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
        showNotice("📺 随心看 #${BiliApp.tvChannelFeed.channelNumber()} · ${item.title.take(18)}")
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
        binding.playerView.player = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
