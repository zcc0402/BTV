package com.bililitetv.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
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
    private var liveLoadJob: Job? = null
    private var cloudFilters: List<String> = emptyList()
    private var lastBackPressMs = 0L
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

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        anchorName = intent.getStringExtra(EXTRA_UNAME).orEmpty()
        binding.tvLiveTitle.text = if (anchorName.isNotBlank()) "$title  ·  $anchorName" else title
        binding.tvLiveMeta.text = "直播中 · 上键/菜单键切换画质与关注 · 返回键退出"

        val renderers = DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val exo = ExoPlayer.Builder(this, renderers).build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    binding.pbLiveLoading.visibility = View.GONE
                    scheduleHideHud()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                binding.pbLiveLoading.visibility = View.GONE
                Toast.makeText(this@LivePlayerActivity, "直播流异常: ${error.message}", Toast.LENGTH_LONG).show()
            }
        })
        player = exo
        binding.livePlayerView.player = exo

        binding.liveDanmakuView.configureStyle(
            authStorage.danmakuTextSizeSp,
            authStorage.danmakuAlpha,
            authStorage.danmakuAreaRatio
        )
        binding.liveDanmakuView.isDanmakuVisible = authStorage.danmakuEnabled

        if (authStorage.danmakuCloudBlockEnabled) {
            lifecycleScope.launch { cloudFilters = biliApi.fetchCloudDanmakuFilters() }
        }
        startLiveDanmaku(authStorage.dedeUserId.toLongOrNull() ?: 0L)
        loadLiveStream(currentLiveQn)
    }

    private fun scheduleHideHud() {
        binding.layoutLiveHud.removeCallbacks(hideLiveHudRunnable)
        binding.layoutLiveHud.postDelayed(hideLiveHudRunnable, 3500L)
    }

    private fun startLiveDanmaku(uid: Long) {
        liveLoadJob?.cancel()
        dmTickJob?.cancel()
        liveDanmakuClient?.disconnect()
        dmTickJob = lifecycleScope.launch {
            while (isActive) {
                delay(16L)
                binding.liveDanmakuView.updatePlayback(0.0, player?.isPlaying == true)
            }
        }
        lifecycleScope.launch {
            val info = biliApi.fetchLiveDanmuInfo(roomId) ?: return@launch
            liveDanmakuClient = LiveDanmakuClient(BiliApp.httpClient.okHttpClient) { dm ->
                val allowed = DanmakuFilter.shouldAllowLive(
                    item = dm,
                    localKeywords = authStorage.getBlockedKeywordList(),
                    cloudKeywords = if (authStorage.danmakuCloudBlockEnabled) cloudFilters else emptyList(),
                    blockColorful = authStorage.danmakuBlockColorful
                )
                if (allowed) {
                    runOnUiThread { binding.liveDanmakuView.pushLiveDanmaku(dm) }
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
                    binding.tvLiveMeta.text = "直播 · ${liveQnLabel(currentLiveQn)} · 上键/菜单键切换画质与关注"

                    val dataSourceFactory = DefaultHttpDataSource.Factory()
                        .setDefaultRequestProperties(
                            mapOf(
                                "Referer" to "https://live.bilibili.com/",
                                "User-Agent" to BiliHttpClient.USER_AGENT
                            )
                        )
                        .setAllowCrossProtocolRedirects(true)
                    val mediaItem = MediaItem.fromUri(info.url)
                    val source = if (info.url.contains(".m3u8")) {
                        HlsMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
                    } else {
                        ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
                    }
                    player?.setMediaSource(source)
                    player?.prepare()
                    player?.playWhenReady = true
                }
                .onFailure { err ->
                    binding.pbLiveLoading.visibility = View.GONE
                    Toast.makeText(this@LivePlayerActivity, "获取直播地址失败: ${err.message}", Toast.LENGTH_LONG).show()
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
        val options = listOf(
            "切换直播画质 (当前: ${liveQnLabel(currentLiveQn)})",
            dmLabel,
            "刷新直播线路",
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
                    Toast.makeText(this, if (next) "已开启直播弹幕" else "已关闭直播弹幕", Toast.LENGTH_SHORT).show()
                }
                2 -> {
                    binding.layoutLiveHud.visibility = View.VISIBLE
                    loadLiveStream(currentLiveQn)
                }
                3 -> {
                    if (anchorUid <= 0L) {
                        Toast.makeText(this, "未获取到主播信息", Toast.LENGTH_SHORT).show()
                    } else {
                        lifecycleScope.launch {
                            val target = !isFollowingAnchor
                            if (biliApi.modifyFollow(anchorUid, target)) {
                                isFollowingAnchor = target
                                Toast.makeText(this@LivePlayerActivity, if (target) "已关注 $anchorName" else "已取消关注", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this@LivePlayerActivity, "操作失败或未登录", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                4 -> {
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
            showLiveMenu()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            binding.layoutLiveHud.visibility = View.VISIBLE
            scheduleHideHud()
            player?.let { if (it.isPlaying) it.pause() else it.play() }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val now = System.currentTimeMillis()
            if (now - lastBackPressMs > 2000L) {
                lastBackPressMs = now
                Toast.makeText(this, "再按一次返回键退出直播间", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        binding.layoutLiveHud.removeCallbacks(hideLiveHudRunnable)
        dmTickJob?.cancel()
        liveDanmakuClient?.disconnect()
        liveDanmakuClient = null
        binding.livePlayerView.player = null
        player?.release()
        player = null
        super.onDestroy()
    }
}
