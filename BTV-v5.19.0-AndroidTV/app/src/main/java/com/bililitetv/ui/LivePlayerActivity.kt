package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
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
import androidx.media3.datasource.DefaultHttpDataSource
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

@OptIn(UnstableApi::class)
class LivePlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOM_ID = "extra_room_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_UNAME = "extra_uname"
    }

    private lateinit var binding: ActivityLivePlayerBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var biliApi: BiliApi
    private var player: ExoPlayer? = null
    private var roomId = 0L
    private var anchorUid = 0L
    private var anchorName = ""
    private var currentLiveQn = 10000
    private var availableLiveQns: List<Int> = listOf(10000, 400, 250, 150)
    private var isFollowingAnchor = false
    private var liveDanmakuClient: LiveDanmakuClient? = null
    private var dmTickJob: Job? = null
    private var liveDanmuConnectJob: Job? = null
    private var isRoomOffline = false
    private var liveLoadJob: Job? = null
    private var cloudFilters: List<String> = emptyList()
    private var lastBackPressMs = 0L
    private var liveStreamUrls: List<String> = emptyList()
    private var activeLineIndex = 0
    private var liveRetryCount = 0
    private var liveRetryJob: Job? = null
    private var liveSleepJob: Job? = null
    private var liveSleepMinutes = 0
    private var liveResizeMode = 0 // 0=自适应, 1=铺满全屏, 2=原始比例
    private val hideLiveHudRunnable = Runnable { binding.layoutLiveHud.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.colorMode = ActivityInfo.COLOR_MODE_HDR
        }
        binding = ActivityLivePlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        roomId = intent.getLongExtra(EXTRA_ROOM_ID, 0L)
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
            .setBufferDurationsMs(2_000, 8_000, 1_000, 1_500)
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
                if (playbackState == Player.STATE_READY) {
                    binding.pbLiveLoading.visibility = View.GONE
                    scheduleHideHud()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.root.keepScreenOn = isPlaying
                if (isPlaying) {
                    liveRetryCount = 0
                    liveRetryJob?.cancel()
                    binding.pbLiveLoading.visibility = View.GONE
                    scheduleHideHud()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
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
                        loadLiveStream(currentLiveQn)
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
            lifecycleScope.launch { cloudFilters = biliApi.fetchCloudDanmakuFilters() }
        }
        startLiveDanmaku(authStorage.dedeUserId.toLongOrNull() ?: 0L)
        loadLiveStream(currentLiveQn)
        scheduleHideHud()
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
        dmTickJob = lifecycleScope.launch {
            while (isActive) {
                delay(16L)
                binding.liveDanmakuView.updatePlayback(0.0, player?.isPlaying == true)
            }
        }
        liveDanmuConnectJob = lifecycleScope.launch {
            val info = biliApi.fetchLiveDanmuInfo(roomId) ?: return@launch
            if (!isActive || isFinishing || isDestroyed) return@launch
            liveDanmakuClient = LiveDanmakuClient(BiliApp.httpClient.okHttpClient) { dm ->
                val allowed = DanmakuFilter.shouldAllowLive(
                    item = dm,
                    localKeywords = authStorage.getBlockedKeywordList(),
                    cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudFilters else emptyList(),
                    blockColorful = authStorage.danmakuBlockColorful
                )
                if (allowed) {
                    runOnUiThread { if (!isFinishing && !isDestroyed) binding.liveDanmakuView.pushLiveDanmaku(dm) }
                }
            }.also { it.connect(roomId, uid, info) }
        }
    }

    private fun loadLiveStream(targetQn: Int) {
        liveLoadJob?.cancel()
        binding.pbLiveLoading.visibility = View.VISIBLE
        liveLoadJob = lifecycleScope.launch {
            runCatching { biliApi.fetchLiveStreamInfo(roomId, targetQn) }
                .onSuccess { info ->
                    currentLiveQn = info.currentQn
                    availableLiveQns = filterSupportedLiveQns(info.availableQns)
                    if (info.uid > 0L) {
                        anchorUid = info.uid
                        lifecycleScope.launch { isFollowingAnchor = biliApi.checkFollowing(anchorUid) }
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
                    binding.pbLiveLoading.visibility = View.GONE
                    TvToast.show(this@LivePlayerActivity, "获取直播地址失败: ${err.message}", 3200L)
                }
        }
    }

    private fun playStreamUrl(streamUrl: String) {
        val lineHint = if (liveStreamUrls.size > 1) "  ·  线路 ${activeLineIndex + 1}/${liveStreamUrls.size}" else ""
        binding.tvLiveMeta.text = "直播 · ${liveQnLabel(currentLiveQn)}$lineHint"
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(
                mapOf(
                    "Referer" to "https://live.bilibili.com/",
                    "User-Agent" to BiliHttpClient.USER_AGENT
                )
            )
            .setAllowCrossProtocolRedirects(true)
        val mediaItem = MediaItem.fromUri(streamUrl)
        val source = if (streamUrl.contains(".m3u8")) {
            HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        } else {
            ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
        }
        player?.setMediaSource(source)
        player?.prepare()
        player?.playWhenReady = true
    }

    private fun showLiveLinePicker() {
        val items = liveStreamUrls.mapIndexed { idx, _ ->
            val mark = if (idx == activeLineIndex) "✓ " else "   "
            "${mark}备用线路 ${idx + 1}"
        } + "   重新拉取最新线路"
        TvDarkModal.showChoiceList(
            context = this,
            title = "切换直播线路",
            items = items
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

    private fun showLiveMenu() {
        val dmLabel = if (binding.liveDanmakuView.isDanmakuVisible) "关闭直播弹幕" else "开启直播弹幕"
        val followLabel = if (isFollowingAnchor) "取消关注主播 ($anchorName)" else "关注主播 ($anchorName)"
        val resizeLabel = when (liveResizeMode) {
            1 -> "铺满全屏"
            2 -> "原始比例"
            else -> "自适应"
        }
        val sleepLabel = if (liveSleepMinutes > 0) "${liveSleepMinutes} 分钟后关闭" else "关闭"
        val options = listOf(
            "切换直播画质 (当前: ${liveQnLabel(currentLiveQn)})",
            dmLabel,
            "切换直播线路 (线路 ${activeLineIndex + 1}/${liveStreamUrls.size.coerceAtLeast(1)})",
            "画面比例  ·  $resizeLabel",
            "定时关闭  ·  $sleepLabel",
            followLabel,
            "进入主播空间"
        )
        TvDarkModal.showChoiceList(
            context = this,
            title = "直播间菜单",
            items = options
        ) { which ->
            when (which) {
                0 -> showLiveQualityPicker()
                1 -> {
                    val next = !binding.liveDanmakuView.isDanmakuVisible
                    authStorage.danmakuEnabled = next
                    binding.liveDanmakuView.isDanmakuVisible = next
                    TvToast.show(this, if (next) "已开启直播弹幕" else "已关闭直播弹幕")
                }
                2 -> showLiveLinePicker()
                3 -> {
                    liveResizeMode = (liveResizeMode + 1) % 3
                    binding.livePlayerView.resizeMode = when (liveResizeMode) {
                        1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                    val nextLabel = when (liveResizeMode) {
                        1 -> "铺满全屏"
                        2 -> "原始比例"
                        else -> "自适应"
                    }
                    TvToast.show(this, "画面比例：$nextLabel")
                }
                4 -> {
                    val steps = listOf(0, 15, 30, 60)
                    val nextMin = steps[(steps.indexOf(liveSleepMinutes) + 1) % steps.size]
                    liveSleepMinutes = nextMin
                    liveSleepJob?.cancel()
                    liveSleepJob = null
                    if (nextMin > 0) {
                        liveSleepJob = lifecycleScope.launch {
                            delay(nextMin * 60_000L)
                            binding.root.keepScreenOn = false
                            TvToast.show(this@LivePlayerActivity, "直播定时已到，已退出直播间")
                            finish()
                        }
                        TvToast.show(this, "已设 $nextMin 分钟后自动退出直播间")
                    } else {
                        TvToast.show(this, "已关闭直播定时")
                    }
                }
                5 -> {
                    if (anchorUid <= 0L) {
                        TvToast.show(this, "未获取到主播信息")
                    } else {
                        lifecycleScope.launch {
                            val target = !isFollowingAnchor
                            if (biliApi.modifyFollow(anchorUid, target)) {
                                isFollowingAnchor = target
                                TvToast.show(this@LivePlayerActivity, if (target) "已关注 $anchorName" else "已取消关注")
                            } else {
                                TvToast.show(this@LivePlayerActivity, "操作失败或未登录")
                            }
                        }
                    }
                }
                6 -> {
                    if (anchorUid > 0L) {
                        startActivity(
                            Intent(this, SpaceActivity::class.java).apply {
                                putExtra(SpaceActivity.EXTRA_MID, anchorUid)
                                putExtra(SpaceActivity.EXTRA_NAME, anchorName)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun showLiveQualityPicker() {
        val labels = availableLiveQns.map { qn ->
            val mark = if (qn == currentLiveQn) "✓ " else "   "
            "$mark${liveQnLabel(qn)}"
        }
        TvDarkModal.showChoiceList(
            context = this,
            title = "选择直播画质",
            items = labels,
            initialSelectedIndex = availableLiveQns.indexOf(currentLiveQn).coerceAtLeast(0)
        ) { which ->
            val qn = availableLiveQns[which]
            if (qn != currentLiveQn) {
                binding.layoutLiveHud.visibility = View.VISIBLE
                loadLiveStream(qn)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            binding.layoutLiveHud.visibility = View.VISIBLE
            scheduleHideHud()
            showLiveMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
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
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs > 2000L) {
                    lastBackPressMs = now
                    TvToast.show(this@LivePlayerActivity, "再按一次返回键退出直播间")
                } else {
                    releaseLivePlayerSilently()
                    finish()
                }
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
        if (isFinishing) {
            releaseLivePlayerSilently()
        } else {
            wasLivePlayingBeforeStop = player?.isPlaying == true
            player?.pause()
        }
    }

    override fun onDestroy() {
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
