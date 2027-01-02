package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivityLivePlayerBinding
import com.bililitetv.network.BiliApi
import com.bililitetv.network.BiliHttpClient
import com.bililitetv.network.LiveDanmakuClient
import com.bililitetv.util.CodecHelper
import com.bililitetv.util.DanmakuFilter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

@OptIn(UnstableApi::class)
class LivePlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOM_ID = "extra_room_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_UNAME = "extra_uname"
        const val EXTRA_ROOM_IDS = "extra_room_ids"
        const val EXTRA_ROOM_TITLES = "extra_room_titles"
        const val EXTRA_ROOM_UNAMES = "extra_room_unames"
        const val EXTRA_ROOM_INDEX = "extra_room_index"

        internal fun stepLiveQn(availableQns: List<Int>, currentQn: Int, delta: Int): Int {
            if (availableQns.size <= 1) return currentQn
            val idx = availableQns.indexOf(currentQn).coerceAtLeast(0)
            val nextIdx = (idx + delta).mod(availableQns.size)
            return availableQns[nextIdx]
        }

        internal const val LIVE_BUFFERING_WATCHDOG_MS = 6_000L

        internal fun shouldReloadOnOkKey(
            isRoomOffline: Boolean,
            hasStreamUrls: Boolean,
            hasPlayerError: Boolean = false,
            isPlayerIdle: Boolean = false
        ): Boolean = isRoomOffline || !hasStreamUrls || hasPlayerError || isPlayerIdle

        internal fun nextLiveLineIndex(currentIndex: Int, totalLines: Int): Int {
            if (totalLines <= 1) return -1
            return (currentIndex.mod(totalLines) + 1) % totalLines
        }

        internal fun adjacentRoomIndices(currentIndex: Int, queueSize: Int): List<Int> {
            if (queueSize <= 1) return emptyList()
            val cur = currentIndex.mod(queueSize)
            val next = (cur + 1) % queueSize
            val prev = (cur - 1).mod(queueSize)
            return listOf(next, prev).distinct().filter { it != cur }
        }
    }

    private lateinit var binding: ActivityLivePlayerBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private var player: ExoPlayer? = null
    private var roomId = 0L
    private var roomQueueIds: LongArray = longArrayOf()
    private var roomQueueTitles: Array<String> = emptyArray()
    private var roomQueueUnames: Array<String> = emptyArray()
    private var roomQueueIndex: Int = 0
    private var anchorUid = 0L
    private var followCheckedForUid: Long = 0L
    private var anchorName = ""
    private var currentLiveQn = 10000
    private var availableLiveQns: List<Int> = listOf(10000, 400, 250, 150)
    private var isFollowingAnchor = false
    private var isModifyingFollowAnchor = false
    private var liveDanmakuClient: LiveDanmakuClient? = null
    private var dmTickJob: Job? = null
    private var liveDanmuConnectJob: Job? = null
    private var isRoomOffline = false
    private var liveLoadJob: Job? = null
    private var liveLoadSeq: Long = 0L
    private var liveLoadStartedAtMs: Long = 0L
    private var loggedLiveReadyForSeq: Long = -1L
    private var livePrefetchJob: Job? = null
    private var cloudFilters: List<String> = emptyList()
    private val liveAntiSpamFilter = com.bililitetv.util.LiveAntiSpamFilter()
    private val recentDanmakuLock = Any()
    private val recentLiveDanmaku = ArrayDeque<com.bililitetv.model.DanmakuItem>()
    private var lastBackPressMs = 0L
    private var liveStreamUrls: List<String> = emptyList()
    private var activeLineIndex = 0
    private var liveRetryCount = 0
    private var liveDecodeFallbackCount = 0
    private var liveRetryJob: Job? = null
    private var liveSleepJob: Job? = null
    private var liveSleepMinutes = 0
    private var liveResizeMode = 0 // 0=自适应, 1=铺满全屏, 2=原始比例
    private var liveMenuDialog: android.app.Dialog? = null
    private val hideLiveHudRunnable = Runnable { binding.layoutLiveHud.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }
        binding = ActivityLivePlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        roomId = intent.getLongExtra(EXTRA_ROOM_ID, 0L)
        roomQueueIds = intent.getLongArrayExtra(EXTRA_ROOM_IDS) ?: longArrayOf()
        roomQueueTitles = intent.getStringArrayExtra(EXTRA_ROOM_TITLES) ?: emptyArray()
        roomQueueUnames = intent.getStringArrayExtra(EXTRA_ROOM_UNAMES) ?: emptyArray()
        roomQueueIndex = intent.getIntExtra(EXTRA_ROOM_INDEX, 0).coerceAtLeast(0)
        if (roomId <= 0L) {
            finish()
            return
        }

        authStorage = BiliApp.authStorage
        biliApi = BiliApp.biliApi
        setupBackNavigation()

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        anchorName = intent.getStringExtra(EXTRA_UNAME).orEmpty()
        binding.tvLiveTitle.text = if (anchorName.isNotBlank()) "$title  ·  $anchorName" else title
        binding.tvLiveMeta.text = "直播中"

        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val liveAudioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        val liveLoadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 8_000, 600, 1_200)
            .build()
        val exo = ExoPlayer.Builder(this, renderers)
            .setLoadControl(liveLoadControl)
            .setAudioAttributes(liveAudioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
            }
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_BUFFERING) {
                    binding.pbLiveLoading.visibility = View.VISIBLE
                    scheduleLiveBufferingWatchdog()
                } else {
                    cancelLiveBufferingWatchdog()
                    binding.pbLiveLoading.visibility = View.GONE
                    if (playbackState == Player.STATE_READY) {
                        if (liveLoadStartedAtMs > 0L && loggedLiveReadyForSeq != liveLoadSeq) {
                            loggedLiveReadyForSeq = liveLoadSeq
                            val readyMs = (SystemClock.elapsedRealtime() - liveLoadStartedAtMs).coerceAtLeast(0L)
                            Log.i("BTV_PERF", "live_ready_ms=$readyMs roomId=$roomId qn=$currentLiveQn line=${activeLineIndex + 1}")
                        }
                        scheduleHideHud()
                        scheduleNextLiveRoomPrefetch()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.root.keepScreenOn = isPlaying
                if (isPlaying) {
                    cancelLiveBufferingWatchdog()
                    liveRetryCount = 0
                    liveRetryJob?.cancel()
                    binding.pbLiveLoading.visibility = View.GONE
                    scheduleHideHud()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelLiveBufferingWatchdog()
                val errorRoomId = roomId
                val isDecodeError = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                if (isDecodeError && liveDecodeFallbackCount < 2) {
                    val lowerQn = com.bililitetv.network.BiliLiveApi.pickLowerLiveQn(currentLiveQn, availableLiveQns)
                    if (lowerQn != null && lowerQn < currentLiveQn) {
                        liveDecodeFallbackCount += 1
                        currentLiveQn = lowerQn
                        binding.pbLiveLoading.visibility = View.VISIBLE
                        TvToast.show(this@LivePlayerActivity, "当前直播画质硬解异常，已自动切换至 ${liveQnLabel(lowerQn)}")
                        loadLiveStream(lowerQn)
                        return
                    }
                }
                if (activeLineIndex + 1 < liveStreamUrls.size) {
                    activeLineIndex += 1
                    binding.pbLiveLoading.visibility = View.VISIBLE
                    TvToast.show(
                        this@LivePlayerActivity,
                        "当前线路波动，自动切换备用线路 (${activeLineIndex + 1}/${liveStreamUrls.size})…"
                    )
                    playStreamUrl(liveStreamUrls[activeLineIndex])
                    return
                }
                if (liveRetryCount < 3) {
                    liveRetryCount += 1
                    val delayMs = (1L shl liveRetryCount) * 1000L // 2s -> 4s -> 8s
                    binding.pbLiveLoading.visibility = View.VISIBLE
                    TvToast.show(this@LivePlayerActivity, "直播断流，${delayMs / 1000}秒后重新拉流 ($liveRetryCount/3)…")
                    liveRetryJob?.cancel()
                    liveRetryJob = lifecycleScope.launch {
                        delay(delayMs)
                        if (!isFinishing && !isDestroyed && roomId == errorRoomId) {
                            loadLiveStream(currentLiveQn)
                        }
                    }
                } else {
                    binding.pbLiveLoading.visibility = View.GONE
                    TvToast.show(this@LivePlayerActivity, "直播流异常: ${error.message ?: "请按菜单键切换线路"}", 3200L)
                }
            }
        })
        player = exo
        binding.livePlayerView.player = exo

        binding.liveDanmakuView.configureStyle(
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
        binding.liveDanmakuView.isDanmakuVisible = authStorage.danmakuEnabled

        if (authStorage.danmakuCloudBlockEnabled) {
            lifecycleScope.launch {
                cloudFilters = runCatching { biliApi.fetchCloudDanmakuFilters() }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    .getOrDefault(emptyList())
            }
        }
        loadLiveStream(currentLiveQn)
        startLiveDanmaku(authStorage.dedeUserId.toLongOrNull() ?: 0L)
        scheduleHideHud()
    }

    private val liveBufferingWatchdogRunnable = Runnable {
        val exo = player ?: return@Runnable
        if (isFinishing || isDestroyed) return@Runnable
        if (exo.playbackState != Player.STATE_BUFFERING || !exo.playWhenReady) return@Runnable
        if (activeLineIndex + 1 < liveStreamUrls.size) {
            activeLineIndex += 1
            binding.pbLiveLoading.visibility = View.VISIBLE
            TvToast.show(
                this@LivePlayerActivity,
                "直播线路卡顿，自动切换备用线路 (${activeLineIndex + 1}/${liveStreamUrls.size})…"
            )
            playStreamUrl(liveStreamUrls[activeLineIndex])
        } else if (liveRetryCount < 3) {
            liveRetryCount += 1
            binding.pbLiveLoading.visibility = View.VISIBLE
            TvToast.show(this@LivePlayerActivity, "直播缓冲超时，自动重新拉流 ($liveRetryCount/3)…")
            loadLiveStream(currentLiveQn)
        }
    }

    private fun scheduleLiveBufferingWatchdog() {
        binding.root.removeCallbacks(liveBufferingWatchdogRunnable)
        binding.root.postDelayed(liveBufferingWatchdogRunnable, LIVE_BUFFERING_WATCHDOG_MS)
    }

    private fun cancelLiveBufferingWatchdog() {
        binding.root.removeCallbacks(liveBufferingWatchdogRunnable)
    }

    private fun scheduleHideHud() {
        binding.layoutLiveHud.removeCallbacks(hideLiveHudRunnable)
        binding.layoutLiveHud.postDelayed(hideLiveHudRunnable, 3500L)
    }

    private fun startLiveDanmaku(uid: Long) {
        dmTickJob?.cancel()
        liveDanmuConnectJob?.cancel()
        liveDanmakuClient?.disconnect()
        liveDanmakuClient = null
        liveAntiSpamFilter.reset()
        synchronized(recentDanmakuLock) { recentLiveDanmaku.clear() }
        binding.liveDanmakuView.setDanmakuList(emptyList())
        val targetRoomId = roomId
        dmTickJob = lifecycleScope.launch {
            while (isActive) {
                val activeRender = binding.liveDanmakuView.isDanmakuVisible && player?.isPlaying == true
                delay(250L)
                binding.liveDanmakuView.updatePlayback(0.0, activeRender)
            }
        }
        liveDanmuConnectJob = lifecycleScope.launch {
            delay(450L)
            val info = runCatching { biliApi.fetchLiveDanmuInfo(targetRoomId) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull() ?: return@launch
            if (!isActive || isFinishing || isDestroyed || targetRoomId != roomId) return@launch
            liveDanmakuClient = LiveDanmakuClient(BiliApp.httpClient.okHttpClient) { dm ->
                if (targetRoomId != roomId) return@LiveDanmakuClient
                if (authStorage.isLiveDanmakuUserBlocked(dm.senderUid, dm.senderName)) {
                    return@LiveDanmakuClient
                }
                synchronized(recentDanmakuLock) {
                    recentLiveDanmaku.addFirst(dm)
                    while (recentLiveDanmaku.size > 60) {
                        recentLiveDanmaku.removeLast()
                    }
                }
                val allowed = DanmakuFilter.shouldAllowLive(
                    item = dm,
                    localKeywords = authStorage.getBlockedKeywordList(),
                    cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudFilters else emptyList(),
                    blockColorful = authStorage.danmakuBlockColorful
                ) && liveAntiSpamFilter.shouldAllow(dm.text, authStorage.liveAntiSpamMode)
                if (allowed) {
                    runOnUiThread {
                        val activeUi = !isFinishing && !isDestroyed && targetRoomId == roomId &&
                            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) &&
                            player?.isPlaying == true
                        if (activeUi) {
                            binding.liveDanmakuView.pushLiveDanmaku(dm)
                        }
                    }
                }
            }.also { it.connect(targetRoomId, uid, info) }
        }
    }

    private fun takePrefetchedLiveStream(targetRoomId: Long, targetQn: Int): com.bililitetv.model.LiveStreamInfo? =
        com.bililitetv.util.LiveStreamPrefetchCache.take(targetRoomId, targetQn)

    private fun scheduleNextLiveRoomPrefetch() {
        val adjIndices = adjacentRoomIndices(roomQueueIndex, roomQueueIds.size)
        if (adjIndices.isEmpty()) return
        val qn = currentLiveQn
        val targetRoomIds = adjIndices.mapNotNull { idx ->
            roomQueueIds.getOrNull(idx)?.takeIf { it > 0L && it != roomId }
        }.distinct()
        if (targetRoomIds.isEmpty()) return

        livePrefetchJob?.cancel()
        livePrefetchJob = lifecycleScope.launch {
            delay(1_000L)
            if (isFinishing || isDestroyed) return@launch
            coroutineScope {
                targetRoomIds.map { targetRoomId ->
                    async {
                if (isFinishing || isDestroyed) return@async
                if (com.bililitetv.util.LiveStreamPrefetchCache.containsFresh(targetRoomId, qn)) return@async
                runCatching {
                    val info = biliApi.fetchLiveStreamInfo(targetRoomId, qn)
                    if (!isFinishing && !isDestroyed && info.liveStatus != 0) {
                        com.bililitetv.util.LiveStreamPrefetchCache.put(targetRoomId, qn, info)
                        BiliApp.httpClient.prewarmMediaConnection(info.url, BiliHttpClient.LIVE_REFERER)
                    }
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                }
            }
                }.awaitAll()
            }
        }
    }

    private fun loadLiveStream(targetQn: Int) {
        liveLoadJob?.cancel()
        livePrefetchJob?.cancel()
        val targetRoomId = roomId
        val myLiveSeq = ++liveLoadSeq
        val startedAtMs = SystemClock.elapsedRealtime()
        liveLoadStartedAtMs = startedAtMs
        binding.pbLiveLoading.visibility = View.VISIBLE
        liveLoadJob = lifecycleScope.launch {
            var usedPrefetch = false
            runCatching {
                val cached = takePrefetchedLiveStream(targetRoomId, targetQn)
                if (cached != null) {
                    usedPrefetch = true
                    cached
                } else {
                    biliApi.fetchLiveStreamInfo(targetRoomId, targetQn)
                }
            }
                .onSuccess { info ->
                    if (myLiveSeq != liveLoadSeq || targetRoomId != roomId || isFinishing || isDestroyed) return@onSuccess
                    val resolveMs = SystemClock.elapsedRealtime() - startedAtMs
                    Log.i("BTV_PERF", "live_resolve_ms=$resolveMs roomId=$targetRoomId qn=${info.currentQn} cached=$usedPrefetch")
                    currentLiveQn = info.currentQn
                    availableLiveQns = filterSupportedLiveQns(info.availableQns)
                    if (info.uid > 0L) {
                        anchorUid = info.uid
                        val checkUid = info.uid
                        if (checkUid != followCheckedForUid) {
                        lifecycleScope.launch {
                            val following = runCatching { biliApi.checkFollowing(checkUid) }
                                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                               .getOrNull()
                          if (following != null && !isFinishing && !isDestroyed && anchorUid == checkUid) {
                                    followCheckedForUid = checkUid
                                    isFollowingAnchor = following
                          }
                        }
                        }
                    }
                    if (info.uname.isNotBlank()) anchorName = info.uname
                    if (info.title.isNotBlank()) {
                        binding.tvLiveTitle.text = "${info.title}  ·  $anchorName"
                    }
                    val validUrls = info.urls.filter { it.isNotBlank() }
                        .ifEmpty { listOfNotNull(info.url.takeIf { it.isNotBlank() }) }
                    if (info.liveStatus == 0 || validUrls.isEmpty()) {
                        isRoomOffline = true
                        binding.pbLiveLoading.visibility = View.GONE
                        binding.layoutLiveHud.visibility = View.VISIBLE
                        binding.layoutLiveHud.removeCallbacks(hideLiveHudRunnable)
                        binding.tvLiveMeta.text = if (info.liveStatus == 2) "轮播中 · 暂无可用流" else "主播当前未开播"
                        if (!isFinishing && !isDestroyed) {
                            val titleText = if (anchorName.isNotBlank()) "$anchorName 当前未开播" else "当前直播间未开播"
                            if (anchorUid > 0L) {
                                TvDarkModal.showMessage(
                                    context = this@LivePlayerActivity,
                                    title = titleText,
                                    message = "主播暂时下播了，可前往主播空间查看往期视频。",
                                    positiveLabel = "进入主播空间"
                                ) {
                                    startActivity(
                                        Intent(this@LivePlayerActivity, SpaceActivity::class.java).apply {
                                            putExtra(SpaceActivity.EXTRA_MID, anchorUid)
                                            putExtra(SpaceActivity.EXTRA_NAME, anchorName)
                                        }
                                    )
                                    finish()
                                }
                            } else {
                                TvToast.show(this@LivePlayerActivity, titleText, 3200L)
                            }
                        }
                        return@onSuccess
                    }
                    isRoomOffline = false
                    liveStreamUrls = validUrls
                    activeLineIndex = 0
                    playStreamUrl(liveStreamUrls[activeLineIndex])
                }
                .onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    if (myLiveSeq != liveLoadSeq || targetRoomId != roomId || isFinishing || isDestroyed) return@onFailure
                    binding.pbLiveLoading.visibility = View.GONE
                    TvToast.show(this@LivePlayerActivity, "获取直播地址失败: ${err.message}", 3200L)
                }
        }
    }

    private fun playStreamUrl(streamUrl: String) {
        val lineHint = if (liveStreamUrls.size > 1) "  ·  线路 ${activeLineIndex + 1}/${liveStreamUrls.size}  ·  左键切线" else ""
        val queueHint = if (roomQueueIds.size > 1) "  ·  右键选台" else ""
        binding.tvLiveMeta.text = "直播 · ${liveQnLabel(currentLiveQn)}$lineHint$queueHint"
        val dataSourceFactory = BiliApp.httpClient.createMediaDataSourceFactory(BiliHttpClient.LIVE_REFERER)
        val mediaItem = MediaItem.fromUri(streamUrl)
        val source = if (streamUrl.contains(".m3u8")) {
            HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        }
        player?.setMediaSource(source)
        player?.prepare()
        val canPlayNow = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
        if (!canPlayNow) wasLivePlayingBeforeStop = true
        player?.playWhenReady = canPlayNow
        val backupIdx = nextLiveLineIndex(activeLineIndex, liveStreamUrls.size)
        if (backupIdx >= 0 && backupIdx != activeLineIndex) {
            BiliApp.httpClient.prewarmMediaConnection(liveStreamUrls[backupIdx], BiliHttpClient.LIVE_REFERER)
        }
    }

    private fun showLiveLinePicker() {
        val items = liveStreamUrls.mapIndexed { idx, _ ->
            val mark = if (idx == activeLineIndex) "✓ " else "   "
            "${mark}线路 ${idx + 1}"
        } + "   刷新全部线路"
        TvDarkModal.showRightSheet(
            context = this,
            title = "直播播放线路",
            subtitle = "按确定切换 · 按左键返回",
            items = items,
            initialSelectedIndex = activeLineIndex.coerceIn(0, items.lastIndex)
        ) { which ->
            liveRetryCount = 0
            binding.layoutLiveHud.visibility = View.VISIBLE
            if (which in liveStreamUrls.indices) {
                activeLineIndex = which
                binding.pbLiveLoading.visibility = View.VISIBLE
                playStreamUrl(liveStreamUrls[activeLineIndex])
                TvToast.show(this, "已切换至线路 ${activeLineIndex + 1}/${liveStreamUrls.size}")
            } else {
                loadLiveStream(currentLiveQn)
            }
        }
    }

    private fun filterSupportedLiveQns(qns: List<Int>): List<Int> {
        val base = qns.ifEmpty { listOf(10000, 400, 250, 150) }
        return base.filter { qn ->
            when {
                qn >= 25000 -> CodecHelper.supportsDolbyVision()
                qn >= 20000 -> CodecHelper.supportsHevc()
                else -> true
            }
        }.ifEmpty { listOf(10000, 400, 250) }
    }

    private fun liveQnLabel(qn: Int): String = when (qn) {
        30000 -> "杜比"
        25000 -> "杜比 / HDR"
        20000 -> "4K"
        10000 -> "原画"
        400 -> "蓝光"
        250 -> "超清"
        150 -> "高清"
        else -> "${qn}P"
    }

    private fun dpLive(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun liveResizeLabel(): String = when (liveResizeMode) {
        1 -> "铺满裁切"
        2 -> "拉伸填充"
        else -> "原始比例"
    }

    private fun applyLiveResizeDelta(delta: Int) {
        liveResizeMode = (liveResizeMode + delta + 3) % 3
        binding.livePlayerView.resizeMode = when (liveResizeMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        TvToast.show(this, "画面比例：${liveResizeLabel()}")
    }

    private fun applyLiveSleepDelta(delta: Int) {
        val steps = listOf(0, 15, 30, 60)
        val curIdx = steps.indexOf(liveSleepMinutes).coerceAtLeast(0)
        val nextMin = steps[(curIdx + delta + steps.size) % steps.size]
        liveSleepMinutes = nextMin
        liveSleepJob?.cancel()
        liveSleepJob = null
        if (nextMin > 0) {
            liveSleepJob = lifecycleScope.launch {
                delay(nextMin * 60_000L)
                if (isFinishing || isDestroyed) return@launch
                binding.root.keepScreenOn = false
                TvToast.show(this@LivePlayerActivity, "直播定时已到，已退出直播间")
                finish()
            }
            TvToast.show(this, "已设 $nextMin 分钟后自动退出直播间")
        } else {
            TvToast.show(this, "已关闭直播定时")
        }
    }

    /**
     * Modern Apple TV / Huya / CloudTV style right-edge frosted glass live control drawer.
     * Keeps the left 70% of the live stream bright & unobstructed and supports direct Left/Right D-pad tuning.
     */
    private fun showLiveMenu() {
        runCatching { liveMenuDialog?.dismiss() }
        liveMenuDialog = null
        val dialog = android.app.Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundResource(com.bililitetv.R.drawable.player_drawer_bg)
            setPadding(dpLive(20), dpLive(20), dpLive(20), dpLive(18))
        }

        // Header block: anchor + live badge + hint
        val headerRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val titleTv = android.widget.TextView(this).apply {
            text = anchorName.ifBlank { "直播间控制" }
            textSize = 18f
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        headerRow.addView(titleTv, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val qnBadge = android.widget.TextView(this).apply {
            text = liveQnLabel(currentLiveQn)
            textSize = 11.5f
            setTextColor(android.graphics.Color.parseColor("#FF22D3EE"))
            setPadding(dpLive(8), dpLive(3), dpLive(8), dpLive(3))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#2622D3EE"))
                cornerRadius = dpLive(6).toFloat()
            }
        }
        headerRow.addView(qnBadge)
        root.addView(headerRow)

        val subHint = android.widget.TextView(this).apply {
            text = "左右键直调参数 · 确定键进入 · 返回键收起"
            textSize = 11.5f
            setTextColor(android.graphics.Color.parseColor("#8E8E93"))
            setPadding(0, dpLive(5), 0, dpLive(14))
        }
        root.addView(subHint)

        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
        }
        val listBox = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dpLive(4), dpLive(2), dpLive(4), dpLive(4))
        }
        var firstFocusRow: View? = null

        fun addSectionLabel(label: String) {
            val tv = android.widget.TextView(this).apply {
                text = label
                textSize = 11.5f
                setTextColor(android.graphics.Color.parseColor("#7E8A9A"))
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(dpLive(6), dpLive(8), dpLive(6), dpLive(6))
            }
            listBox.addView(tv)
        }

        fun addControlRow(
            label: String,
            valueProvider: () -> String,
            accentProvider: () -> Boolean = { false },
            onAdjust: ((Int) -> Unit)? = null,
            onClick: () -> Unit
        ): View {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(com.bililitetv.R.drawable.setting_row_bg)
                setPadding(dpLive(14), dpLive(11), dpLive(14), dpLive(11))
                isFocusable = true
                isClickable = true
            }
            val nameTv = android.widget.TextView(this).apply {
                text = label
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isDuplicateParentStateEnabled = true
                setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@LivePlayerActivity, com.bililitetv.R.color.setting_row_text_color))
            }
            val valTv = android.widget.TextView(this).apply {
                textSize = 12.5f
                maxLines = 1
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(dpLive(10), dpLive(3), dpLive(10), dpLive(3))
            }
            fun refreshValue(focused: Boolean = row.hasFocus()) {
                nameTv.setTextColor(
                    if (focused) android.graphics.Color.parseColor("#FF000000")
                    else android.graphics.Color.parseColor("#FFF2F2F7")
                )
                valTv.text = valueProvider()
                val accented = accentProvider()
                if (focused) {
                    valTv.setTextColor(
                        if (accented) android.graphics.Color.parseColor("#FF006B7D")
                        else android.graphics.Color.parseColor("#FF111827")
                    )
                    valTv.background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(
                            if (accented) android.graphics.Color.parseColor("#2606B6D4")
                            else android.graphics.Color.parseColor("#14000000")
                        )
                        cornerRadius = dpLive(8).toFloat()
                    }
                } else {
                    valTv.setTextColor(
                        if (accented) android.graphics.Color.parseColor("#FF22D3EE")
                        else android.graphics.Color.parseColor("#FFD1D6E0")
                    )
                    valTv.background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(
                            if (accented) android.graphics.Color.parseColor("#2822D3EE")
                            else android.graphics.Color.parseColor("#1EFFFFFF")
                        )
                        cornerRadius = dpLive(8).toFloat()
                    }
                }
            }
            refreshValue(false)

            row.addView(nameTv, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpLive(10)
            })
            row.addView(valTv)
            row.setOnFocusChangeListener { v, hasFocus ->
                refreshValue(hasFocus)
                v.animate().cancel()
                v.animate().scaleX(if (hasFocus) 1.02f else 1f).scaleY(if (hasFocus) 1.02f else 1f).setDuration(100L).start()
            }
            row.setOnClickListener {
                onClick()
                refreshValue()
                qnBadge.text = liveQnLabel(currentLiveQn)
            }
            row.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (onAdjust != null) {
                            onAdjust(+1)
                            refreshValue()
                            qnBadge.text = liveQnLabel(currentLiveQn)
                            true
                        } else false
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (onAdjust != null) {
                            onAdjust(-1)
                            refreshValue()
                            qnBadge.text = liveQnLabel(currentLiveQn)
                            true
                        } else {
                            dialog.dismiss()
                            true
                        }
                    }
                    else -> false
                }
            }
            listBox.addView(
                row,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpLive(6) }
            )
            if (firstFocusRow == null) firstFocusRow = row
            return row
        }

        // Section 1: 画质与线路
        addSectionLabel("画质与线路")
        addControlRow(
            label = "直播画质",
            valueProvider = { "${liveQnLabel(currentLiveQn)} ◂▸" },
            accentProvider = { true },
            onAdjust = { delta ->
                val nextQn = stepLiveQn(availableLiveQns, currentLiveQn, delta)
                if (nextQn != currentLiveQn) {
                    currentLiveQn = nextQn
                    liveDecodeFallbackCount = 0
                    binding.layoutLiveHud.visibility = View.VISIBLE
                    loadLiveStream(nextQn)
                }
            },
            onClick = {
                dialog.dismiss()
                showLiveQualityPicker()
            }
        )
        addControlRow(
            label = "播放线路",
            valueProvider = { "线路 ${activeLineIndex + 1}/${liveStreamUrls.size.coerceAtLeast(1)} ◂▸" },
            onAdjust = { delta ->
                if (liveStreamUrls.size > 1) {
                    liveRetryCount = 0
                    activeLineIndex = (activeLineIndex + delta + liveStreamUrls.size) % liveStreamUrls.size
                    binding.pbLiveLoading.visibility = View.VISIBLE
                    playStreamUrl(liveStreamUrls[activeLineIndex])
                    TvToast.show(this, "已切换至线路 ${activeLineIndex + 1}/${liveStreamUrls.size}")
                }
            },
            onClick = {
                dialog.dismiss()
                showLiveLinePicker()
            }
        )
        addControlRow(
            label = "画面比例",
            valueProvider = { "${liveResizeLabel()} ◂▸" },
            onAdjust = { delta -> applyLiveResizeDelta(delta) },
            onClick = { applyLiveResizeDelta(+1) }
        )

        // Section 2: 弹幕与定时
        addSectionLabel("弹幕与定时")
        addControlRow(
            label = "直播弹幕",
            valueProvider = { if (binding.liveDanmakuView.isDanmakuVisible) "已开启" else "已关闭" },
            accentProvider = { binding.liveDanmakuView.isDanmakuVisible },
            onAdjust = { _ ->
                val next = !binding.liveDanmakuView.isDanmakuVisible
                authStorage.danmakuEnabled = next
                binding.liveDanmakuView.isDanmakuVisible = next
                TvToast.show(this, if (next) "已开启直播弹幕" else "已关闭直播弹幕")
            },
            onClick = {
                val next = !binding.liveDanmakuView.isDanmakuVisible
                authStorage.danmakuEnabled = next
                binding.liveDanmakuView.isDanmakuVisible = next
                TvToast.show(this, if (next) "已开启直播弹幕" else "已关闭直播弹幕")
            }
        )
        addControlRow(
            label = "防刷屏过滤",
            valueProvider = {
                when (authStorage.liveAntiSpamMode) {
                    0 -> "关闭 ◂▸"
                    2 -> "强力 ◂▸"
                    else -> "标准 ◂▸"
                }
            },
            accentProvider = { authStorage.liveAntiSpamMode > 0 },
            onAdjust = { delta ->
                val next = (authStorage.liveAntiSpamMode + delta + 3) % 3
                authStorage.liveAntiSpamMode = next
                liveAntiSpamFilter.reset()
                TvToast.show(this, "防刷屏过滤：${authStorage.liveAntiSpamModeLabel()}")
            },
            onClick = {
                val next = (authStorage.liveAntiSpamMode + 1) % 3
                authStorage.liveAntiSpamMode = next
                liveAntiSpamFilter.reset()
                TvToast.show(this, "防刷屏过滤：${authStorage.liveAntiSpamModeLabel()}")
            }
        )
        addControlRow(
            label = "弹幕列表 · 选人屏蔽",
            valueProvider = {
                val n = synchronized(recentDanmakuLock) { recentLiveDanmaku.size }
                if (n > 0) "最近 ${n} 条 ▸" else "暂无弹幕"
            },
            onClick = {
                dialog.dismiss()
                showRecentDanmakuBlockPicker()
            }
        )
        addControlRow(
            label = "已屏蔽弹幕用户",
            valueProvider = {
                val n = authStorage.getBlockedLiveDanmakuUsers().size
                if (n > 0) "${n} 人 ▸" else "0 人"
            },
            onClick = {
                dialog.dismiss()
                showBlockedLiveUsersManager()
            }
        )
        addControlRow(
            label = "添加弹幕屏蔽词",
            valueProvider = {
                val n = authStorage.getBlockedKeywordList().size
                if (n > 0) "已设 ${n} 条 ▸" else "添加 ▸"
            },
            onClick = {
                dialog.dismiss()
                TvDarkModal.showTextInput(
                    context = this,
                    title = "添加直播弹幕屏蔽词",
                    initialText = "",
                    hint = "输入想屏蔽的刷屏词（支持逗号分隔多个）",
                    confirmLabel = "添加屏蔽"
                ) { raw ->
                    val words = raw.split(",", "，", "\n").map { it.trim() }.filter { it.isNotEmpty() }
                    if (words.isNotEmpty()) {
                        words.forEach { authStorage.addBlockedKeyword(it) }
                        TvToast.show(this, "已添加 ${words.size} 个屏蔽词，立即生效")
                    }
                }
            }
        )
        addControlRow(
            label = "定时关闭",
            valueProvider = { if (liveSleepMinutes > 0) "${liveSleepMinutes}分钟 ◂▸" else "关闭 ◂▸" },
            accentProvider = { liveSleepMinutes > 0 },
            onAdjust = { delta -> applyLiveSleepDelta(delta) },
            onClick = { applyLiveSleepDelta(+1) }
        )

        // Section 3: 直播间与主播
        addSectionLabel("直播间与主播")
        if (roomQueueIds.size > 1) {
            addControlRow(
                label = "切换直播间",
                valueProvider = { "${roomQueueIndex + 1}/${roomQueueIds.size} ▸" },
                onClick = {
                    dialog.dismiss()
                    showLiveChannelDrawer()
                }
            )
        }
        var followRowRefresh: (() -> Unit)? = null
        val followRow = addControlRow(
            label = "关注主播",
            valueProvider = { if (isFollowingAnchor) "已关注" else "+ 关注" },
            accentProvider = { isFollowingAnchor },
            onClick = {
                if (anchorUid <= 0L) {
                    TvToast.show(this, "未获取到主播信息")
                } else if (!isModifyingFollowAnchor) {
                    isModifyingFollowAnchor = true
                    val targetUid = anchorUid
                    val targetName = anchorName
                    val target = !isFollowingAnchor
                    lifecycleScope.launch {
                        try {
                            val ok = runCatching { biliApi.modifyFollow(targetUid, target) }.getOrElse { err ->
                                if (err is kotlinx.coroutines.CancellationException) throw err
                                false
                            }
                            if (isFinishing || isDestroyed) return@launch
                            if (ok) {
                                if (anchorUid == targetUid) {
                                    isFollowingAnchor = target
                                    if (dialog.isShowing) followRowRefresh?.invoke()
                                }
                                TvToast.show(this@LivePlayerActivity, if (target) "已关注 $targetName" else "已取消关注")
                            } else {
                                TvToast.show(this@LivePlayerActivity, "操作失败或未登录")
                            }
                        } finally {
                            isModifyingFollowAnchor = false
                        }
                    }
                }
            }
        )
        followRowRefresh = {
            val valView = (followRow as? android.widget.LinearLayout)?.getChildAt(1) as? android.widget.TextView
            val focused = followRow.hasFocus()
            valView?.text = if (isFollowingAnchor) "已关注" else "+ 关注"
            if (focused) {
                valView?.setTextColor(
                    if (isFollowingAnchor) android.graphics.Color.parseColor("#FF006B7D")
                    else android.graphics.Color.parseColor("#FF111827")
                )
                valView?.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(
                        if (isFollowingAnchor) android.graphics.Color.parseColor("#2606B6D4")
                        else android.graphics.Color.parseColor("#14000000")
                    )
                    cornerRadius = dpLive(8).toFloat()
                }
            } else {
                valView?.setTextColor(
                    if (isFollowingAnchor) android.graphics.Color.parseColor("#FF22D3EE")
                    else android.graphics.Color.parseColor("#FFD1D6E0")
                )
                valView?.background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(
                        if (isFollowingAnchor) android.graphics.Color.parseColor("#2822D3EE")
                        else android.graphics.Color.parseColor("#1EFFFFFF")
                    )
                    cornerRadius = dpLive(8).toFloat()
                }
            }
        }
        addControlRow(
            label = "主播空间",
            valueProvider = { "查看主页 ▸" },
            onClick = {
                if (anchorUid > 0L) {
                    dialog.dismiss()
                    startActivity(
                        Intent(this, SpaceActivity::class.java).apply {
                            putExtra(SpaceActivity.EXTRA_MID, anchorUid)
                            putExtra(SpaceActivity.EXTRA_NAME, anchorName)
                        }
                    )
                } else {
                    TvToast.show(this, "未获取到主播信息")
                }
            }
        )

        scroll.addView(listBox)
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.window?.let { win ->
            win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val params = win.attributes
            params.gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
            params.width = dpLive(364)
            params.height = (resources.displayMetrics.heightPixels - dpLive(36)).coerceAtLeast(dpLive(400))
            params.x = dpLive(16)
            win.attributes = params
        }
        if (!isFinishing && !isDestroyed) {
            dialog.setOnDismissListener {
                if (liveMenuDialog === dialog) liveMenuDialog = null
                TvToast.clearOverlayWindow(dialog.window)
            }
            val shown = runCatching { dialog.show(); true }.getOrDefault(false)
            if (shown) {
                liveMenuDialog = dialog
                TvToast.setOverlayWindow(dialog.window)
                firstFocusRow?.post {
                    if (!isFinishing && !isDestroyed && dialog.isShowing) {
                        firstFocusRow?.requestFocus()
                    }
                }
            }
        }
    }

    private fun showRecentDanmakuBlockPicker() {
        val snapshot = synchronized(recentDanmakuLock) { recentLiveDanmaku.toList() }
        if (snapshot.isEmpty()) {
            TvToast.show(this, "当前暂无近期弹幕，请稍后再试")
            return
        }
        val labels = snapshot.map { dm ->
            val who = dm.senderName.ifBlank { if (dm.senderUid > 0L) "UID ${dm.senderUid}" else "匿名观众" }
            "${who.take(10)}：${dm.text.take(26)}"
        }
        TvDarkModal.showRightSheet(
            context = this,
            title = "最近弹幕（选中屏蔽发弹幕的人）",
            subtitle = "最新在上 · 按确定键屏蔽该用户或词条",
            items = labels,
            initialSelectedIndex = 0
        ) { idx ->
            val picked = snapshot.getOrNull(idx) ?: return@showRightSheet
            val who = picked.senderName.ifBlank { if (picked.senderUid > 0L) "UID ${picked.senderUid}" else "" }
            val canBlockUser = picked.senderUid > 0L || picked.senderName.isNotBlank()
            val actions = buildList<String> {
                if (canBlockUser) add("屏蔽「${who.take(14)}」的所有弹幕")
                add("屏蔽这条弹幕内容（加入屏蔽词）")
            }
            TvDarkModal.showChoiceList(
                context = this,
                title = picked.text.take(24),
                items = actions
            ) { choice ->
                if (canBlockUser && choice == 0) {
                    if (authStorage.blockLiveDanmakuUser(picked.senderUid, picked.senderName)) {
                        synchronized(recentDanmakuLock) {
                            recentLiveDanmaku.removeAll { item ->
                                (picked.senderUid > 0L && item.senderUid == picked.senderUid) ||
                                    (picked.senderName.isNotBlank() && item.senderName.equals(picked.senderName, ignoreCase = true))
                            }
                        }
                        TvToast.show(this, "已屏蔽「${who.take(14)}」，后续不再显示 TA 的弹幕")
                    }
                } else {
                    authStorage.addBlockedKeyword(picked.text)
                    TvToast.show(this, "已将该弹幕内容加入屏蔽词")
                }
            }
        }
    }

    private fun showBlockedLiveUsersManager() {
        val blocked = authStorage.getBlockedLiveDanmakuUsers()
        if (blocked.isEmpty()) {
            TvToast.show(this, "当前没有已屏蔽的弹幕用户")
            return
        }
        val labels = blocked.map { (_, name) -> "$name（点击解除屏蔽）" }
        TvDarkModal.showRightSheet(
            context = this,
            title = "已屏蔽弹幕用户 (${blocked.size})",
            subtitle = "按确定键可解除对该用户的屏蔽",
            items = labels,
            initialSelectedIndex = 0
        ) { idx ->
            val (key, name) = blocked.getOrNull(idx) ?: return@showRightSheet
            authStorage.unblockLiveDanmakuUser(key)
            TvToast.show(this, "已解除对「$name」的弹幕屏蔽")
        }
    }

    private fun showLiveQualityPicker() {
        val labels = availableLiveQns.map { qn ->
            val mark = if (qn == currentLiveQn) "✓ " else "   "
            "$mark${liveQnLabel(qn)}"
        }
        TvDarkModal.showRightSheet(
            context = this,
            title = "选择直播画质",
            subtitle = "按确定切换 · 按左键返回",
            items = labels,
            initialSelectedIndex = availableLiveQns.indexOf(currentLiveQn).coerceAtLeast(0)
        ) { which ->
            val qn = availableLiveQns[which]
            if (qn != currentLiveQn) {
                liveDecodeFallbackCount = 0
                binding.layoutLiveHud.visibility = View.VISIBLE
                loadLiveStream(qn)
            }
        }
    }

    private fun showLiveChannelDrawer() {
        if (roomQueueIds.size <= 1) {
            TvToast.show(this, "当前列表暂无其他直播间可切换")
            return
        }
        val labels = roomQueueIds.indices.map { idx ->
            val mark = if (idx == roomQueueIndex) "▶ " else "   "
            val title = roomQueueTitles.getOrNull(idx).orEmpty().ifBlank { "直播间 ${roomQueueIds[idx]}" }
            val uname = roomQueueUnames.getOrNull(idx).orEmpty()
            if (uname.isNotBlank()) "$mark$title  ·  $uname" else "$mark$title"
        }
        TvDarkModal.showRightSheet(
            context = this,
            title = "直播间换台 (${roomQueueIndex + 1}/${roomQueueIds.size})",
            items = labels,
            initialSelectedIndex = roomQueueIndex,
            subtitle = "按确定切台 · 按左键收起"
        ) { which ->
            if (which != roomQueueIndex) {
                switchToLiveRoomIndex(which)
            }
        }
    }

    private fun switchToLiveRoomIndex(targetIndex: Int) {
        if (roomQueueIds.isEmpty()) return
        runCatching { liveMenuDialog?.dismiss() }
        liveMenuDialog = null
        roomQueueIndex = targetIndex.coerceIn(0, roomQueueIds.lastIndex)
        roomId = roomQueueIds[roomQueueIndex]
        val nextTitle = roomQueueTitles.getOrNull(roomQueueIndex).orEmpty()
        anchorName = roomQueueUnames.getOrNull(roomQueueIndex).orEmpty()
        anchorUid = 0L
        isFollowingAnchor = false
        isRoomOffline = false
        liveRetryCount = 0
        liveDecodeFallbackCount = 0
        liveRetryJob?.cancel()
        cancelLiveBufferingWatchdog()
        player?.pause()
        player?.clearMediaItems()
        binding.liveDanmakuView.setDanmakuList(emptyList())
        liveStreamUrls = emptyList()
        activeLineIndex = 0
        binding.tvLiveTitle.text = if (anchorName.isNotBlank()) "$nextTitle  ·  $anchorName" else nextTitle
        binding.tvLiveMeta.text = "切换直播间 (${roomQueueIndex + 1}/${roomQueueIds.size})…"
        binding.layoutLiveHud.visibility = View.VISIBLE
        scheduleHideHud()
        loadLiveStream(currentLiveQn)
        startLiveDanmaku(authStorage.dedeUserId.toLongOrNull() ?: 0L)
    }

    private fun switchNextLiveLine() {
        binding.layoutLiveHud.visibility = View.VISIBLE
        scheduleHideHud()
        liveRetryCount = 0
        liveDecodeFallbackCount = 0
        liveRetryJob?.cancel()
        val nextIdx = nextLiveLineIndex(activeLineIndex, liveStreamUrls.size)
        if (nextIdx >= 0) {
            activeLineIndex = nextIdx
            playStreamUrl(liveStreamUrls[activeLineIndex])
            TvToast.show(this, "已切换至线路 ${activeLineIndex + 1}/${liveStreamUrls.size}")
        } else {
            TvToast.show(this, "当前仅 1 条线路，正在刷新直播流…")
            loadLiveStream(currentLiveQn)
        }
    }

    private fun zapLiveRoom(delta: Int) {
        if (roomQueueIds.size <= 1) {
            TvToast.show(this, "当前列表暂无其他直播间可切换")
            return
        }
        switchToLiveRoomIndex((roomQueueIndex + delta + roomQueueIds.size) % roomQueueIds.size)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_UP || keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
            zapLiveRoom(+1)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            zapLiveRoom(-1)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            switchNextLiveLine()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (roomQueueIds.size > 1) {
                showLiveChannelDrawer()
            } else {
                binding.layoutLiveHud.visibility = View.VISIBLE
                scheduleHideHud()
                showLiveMenu()
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            binding.layoutLiveHud.visibility = View.VISIBLE
            scheduleHideHud()
            showLiveMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (binding.layoutLiveHud.visibility == View.VISIBLE) {
                binding.layoutLiveHud.visibility = View.GONE
            } else {
                binding.layoutLiveHud.visibility = View.VISIBLE
                scheduleHideHud()
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            binding.layoutLiveHud.visibility = View.VISIBLE
            scheduleHideHud()
            val exoNow = player
            if (shouldReloadOnOkKey(
                    isRoomOffline = isRoomOffline,
                    hasStreamUrls = liveStreamUrls.isNotEmpty(),
                    hasPlayerError = exoNow?.playerError != null,
                    isPlayerIdle = exoNow?.playbackState == Player.STATE_IDLE
                )
            ) {
                liveRetryCount = 0
                liveDecodeFallbackCount = 0
                liveRetryJob?.cancel()
                TvToast.show(this, "正在重新获取直播流…")
                loadLiveStream(currentLiveQn)
                return true
            }
            player?.let { exo ->
                if (exo.isPlaying) {
                    exo.pause()
                    TvToast.show(this, "已暂停直播（再按确定回到最新画面）")
                } else {
                    exo.seekToDefaultPosition()
                    exo.prepare()
                    exo.play()
                    TvToast.show(this, "已回到直播最新画面")
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isRoomOffline) {
                    releaseLivePlayerSilently()
                    finish()
                    return
                }
                if (binding.layoutLiveHud.visibility == View.VISIBLE) {
                    binding.layoutLiveHud.visibility = View.GONE
                    return
                }
                if (authStorage.confirmBackToExit) {
                    val now = System.currentTimeMillis()
                    if (now - lastBackPressMs > 2000L) {
                        lastBackPressMs = now
                        TvToast.show(this@LivePlayerActivity, "再按一次返回键退出直播间")
                        return
                    }
                }
                releaseLivePlayerSilently()
                finish()
            }
        })
    }

    private fun releaseLivePlayerSilently() {
        binding.root.keepScreenOn = false
        val exo = player ?: return
        player = null
        runCatching {
            exo.volume = 0f
            exo.playWhenReady = false
            exo.pause()
            exo.stop()
            exo.clearMediaItems()
        }
        binding.livePlayerView.player = null
        runCatching { exo.release() }
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) releaseLivePlayerSilently()
    }

    private var wasLivePlayingBeforeStop = false

    override fun onStart() {
        super.onStart()
        if (wasLivePlayingBeforeStop && !isFinishing) {
            wasLivePlayingBeforeStop = false
            player?.let { exo ->
                exo.seekToDefaultPosition()
                exo.prepare()
                exo.play()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        cancelLiveBufferingWatchdog()
        if (isFinishing) {
            releaseLivePlayerSilently()
        } else {
            wasLivePlayingBeforeStop = wasLivePlayingBeforeStop || (player?.playWhenReady == true)
            player?.pause()
        }
    }

    override fun onDestroy() {
        runCatching { liveMenuDialog?.dismiss() }
        liveMenuDialog = null
        cancelLiveBufferingWatchdog()
        binding.layoutLiveHud.removeCallbacks(hideLiveHudRunnable)
        liveLoadJob?.cancel()
        liveRetryJob?.cancel()
        liveSleepJob?.cancel()
        dmTickJob?.cancel()
        liveDanmuConnectJob?.cancel()
        liveDanmakuClient?.disconnect()
        liveDanmakuClient = null
        releaseLivePlayerSilently()
        super.onDestroy()
    }
}
