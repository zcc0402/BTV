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

/**
 * Player modal pickers, settings menus, danmaku/subtitle/audio-track/interaction dialogs.
 */

internal fun PlayerActivity.showQualityPicker(fromQuickMenu: Boolean = false) {
    if (availableQns.isEmpty()) return
    val labels = availableQns.map { qn ->
        val mark = if (qn == currentQn) "✓ " else "   "
        "$mark${AuthStorage.qnToLabel(qn)}"
    }
   var selected = false
    TvDarkModal.showRightSheet(
        context = this,
        title = "选择画质",
        items = labels,
        initialSelectedIndex = availableQns.indexOf(currentQn).coerceAtLeast(0),
        onDismiss = { if (!selected && fromQuickMenu && !isFinishing && !isDestroyed) { lastFocusedQuickMenuBtnId = binding.btnQuickQuality.id; setQuickMenuVisible(true) } }
    ) { which ->
       selected = true
        val targetQn = availableQns[which]
        if (targetQn != currentQn) {
            switchQualityInPlace(targetQn)
        }
        binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
        if (player?.isPlaying == true) {
            binding.layoutCustomController.postDelayed(hideQuickBarIdleRunnable, 2800L)
        }
    }
}

internal fun PlayerActivity.switchQualityInPlace(targetQn: Int) {
    val cid = cids.getOrNull(currentPartIndex) ?: return
    val epId = epIds.getOrNull(currentPartIndex) ?: 0L
    val resumeMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
    val wasPlaying = player?.isPlaying ?: true
    val prevQn = currentQn
    currentQn = targetQn
    cdnIndex = 0
    usingFallbackAudio = false
    setQuickMenuVisible(false)
    binding.pbPlayerLoading.visibility = View.VISIBLE
    showNotice("正在切换画质: ${AuthStorage.qnToLabel(targetQn)}…")

    partSessionGen += 1L
    val sessionGen = partSessionGen
    loadPartJob?.cancel()
    loadPartJob = lifecycleScope.launch {
        runCatching {
            biliApi.fetchPlayStream(bvid, cid, targetQn, epId = epId)
        }.onSuccess { streamInfo ->
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@onSuccess
            currentStreamInfo = streamInfo
            activeAudioTrackIndex = streamInfo.activeAudioIndex
            currentQn = streamInfo.actualQn
            currentQualityLabel = streamInfo.qualityLabel
            if (streamInfo.availableQns.isNotEmpty()) availableQns = streamInfo.availableQns
            updateMenuLabels()
            startExoPlayback(streamInfo, resumeSec = 0, resumeMsOverride = resumeMs, autoPlay = wasPlaying)
            val msg = if (streamInfo.actualQn == targetQn) {
                "已切换: ${streamInfo.qualityLabel}"
            } else {
                "当前账号/片源实际匹配: ${streamInfo.qualityLabel}"
            }
            showNotice(msg)
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            if (sessionGen != partSessionGen || isFinishing || isDestroyed) return@onFailure
            currentQn = prevQn
            binding.pbPlayerLoading.visibility = View.GONE
            TvToast.show(this@switchQualityInPlace, "画质切换失败: ${err.message}", 2800L)
        }
    }
}

internal fun PlayerActivity.showSpeedPicker(fromQuickMenu: Boolean = false) {
    val capsuleSpeeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f, 4.0f)
    val curSpeed = speedSteps.getOrElse(speedIndex) { 1.0f }
    val initCapsuleIdx = capsuleSpeeds.indices.minByOrNull { kotlin.math.abs(capsuleSpeeds[it] - curSpeed) } ?: 2
if (PlayerActivity.shouldUseRightSheetForSpeed(fromQuickMenu, isCustomControllerVisible())) { val labels = capsuleSpeeds.mapIndexed { idx, sp -> val mark = if (idx == initCapsuleIdx) "✓ " else "   "; "$mark${sp}×" }; var selected = false; TvDarkModal.showRightSheet(context = this, title = "播放倍速", items = labels, initialSelectedIndex = initCapsuleIdx, subtitle = "按确定选择 · 按左键/返回关闭", onDismiss = { if (!selected && fromQuickMenu && !isFinishing && !isDestroyed) { lastFocusedQuickMenuBtnId = binding.btnQuickSpeed.id; setQuickMenuVisible(true) } }) { which -> selected = true; val speed = capsuleSpeeds[which]; speedIndex = speedSteps.indices.minByOrNull { kotlin.math.abs(speedSteps[it] - speed) } ?: 2; applyPlaybackSpeed(speed); updateMenuLabels(); showNotice("播放倍速 ${speed}×") }; return }
    val anchor = if (isCustomControllerVisible() && binding.btnCtrlSpeed.visibility == View.VISIBLE) {
        binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
        binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
        binding.btnCtrlSpeed
    } else null
    TvDarkModal.showSpeedCapsule(
        context = this,
        speeds = capsuleSpeeds,
        initialSelectedIndex = initCapsuleIdx,
        anchorView = anchor,
        onDismiss = {
            if (!isFinishing && !isDestroyed && anchor != null && isCustomControllerVisible()) {
                setCtrlQuickBarFocusable(true)
                binding.btnCtrlSpeed.requestFocus()
                scheduleQuickBarIdleHide()
            }
        }
    ) { which ->
        val speed = capsuleSpeeds[which]
        speedIndex = speedSteps.indices.minByOrNull { kotlin.math.abs(speedSteps[it] - speed) } ?: 2
        applyPlaybackSpeed(speed)
        updateMenuLabels()
        showNotice("播放倍速 ${speed}×")
    }
}

internal fun PlayerActivity.showEpisodePicker() {
    if (cids.size > 1) {
        val labels = cids.indices.map { idx ->
            val mark = if (idx == currentPartIndex) "▶ " else "   "
            val name = partTitles.getOrNull(idx).orEmpty().ifBlank { "第 ${idx + 1} 集" }
            "$mark$name"
        }
        TvDarkModal.showRightSheet(
            context = this,
            title = "分P / 合集队列 (${currentPartIndex + 1}/${cids.size})",
            items = labels,
            initialSelectedIndex = currentPartIndex,
            subtitle = "按确定切集 · 按左键收起"
        ) { which ->
            if (which != currentPartIndex) {
                currentPartIndex = which
                setQuickMenuVisible(false)
                loadPart(currentPartIndex, resumeSec = 0)
            }
        }
        return
    }

    if (relatedVideos.isEmpty()) {
        showNotice("当前暂无待播视频")
        return
    }
    val curTitle = binding.tvPlayerTitle.text?.toString().orEmpty().ifBlank { "当前视频" }
    val queueItems = relatedVideos.take(24)
    val labels = buildList<String> {
        add("▶ 当前播放 · $curTitle")
        queueItems.forEachIndexed { idx, v ->
            val up = v.author.takeIf { it.isNotBlank() }?.let { "  ·  $it" }.orEmpty()
            add("${idx + 1}. ${v.title}$up")
        }
    }
    TvDarkModal.showRightSheet(
        context = this,
        title = "待播队列 (${queueItems.size})",
        items = labels,
        initialSelectedIndex = if (queueItems.isNotEmpty()) 1 else 0,
        subtitle = "确定切播 · 菜单/长按移出队列 · 左键收起",
        onItemRemove = { which ->
            if (which <= 0) {
                showNotice("当前播放的视频无法移出")
            } else {
                val target = queueItems.getOrNull(which - 1)
                if (target != null) {
                    relatedVideos = relatedVideos.filterNot { it.bvid == target.bvid }
                    updateMenuLabels()
                    if (binding.layoutRelatedShelf.visibility == View.VISIBLE && shelfTabMode == 0) {
                        refreshRelatedShelfContent()
                    }
                    showNotice("已移出待播：${target.title.take(14)}")
                    if (relatedVideos.isNotEmpty()) {
                        showEpisodePicker()
                    }
                }
            }
        }
    ) { which ->
        if (which > 0) {
            val target = queueItems.getOrNull(which - 1) ?: return@showRightSheet
            setQuickMenuVisible(false)
            switchToVideoInPlace(target)
        }
    }
}

internal fun PlayerActivity.showSleepTimerPicker() {
    val options = listOf("关闭定时", "15 分钟后关闭", "30 分钟后关闭", "60 分钟后关闭", "播完本集后关闭")
    val initIdx = when (sleepMode) {
        15 -> 1
        30 -> 2
        60 -> 3
        -1 -> 4
        else -> 0
    }
    TvDarkModal.showRightSheet(this, "睡眠定时关闭", options, initIdx) { which ->
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        when (which) {
            0 -> {
                sleepMode = 0
                sleepEndRealtimeMs = 0L
                applyPlayEndMode()
                showNotice("已关闭睡眠定时")
            }
            1, 2, 3 -> {
                val mins = listOf(0, 15, 30, 60)[which]
                sleepMode = mins
                sleepEndRealtimeMs = android.os.SystemClock.elapsedRealtime() + mins * 60_000L
                sleepTimerJob = lifecycleScope.launch {
                    delay(mins * 60_000L)
                    if (isFinishing || isDestroyed) return@launch
                    sleepMode = 0
                    reportFinalProgress()
                    player?.pause()
                    binding.root.keepScreenOn = false
                    TvToast.show(this@showSleepTimerPicker, "睡眠定时已到，已暂停并退出")
                    finish()
                }
                showNotice("已设 $mins 分钟后自动关闭")
            }
            4 -> {
                sleepMode = -1
                sleepEndRealtimeMs = 0L
                applyPlayEndMode()
                showNotice("将在本集播完后自动退出")
            }
        }
    }
}

internal fun PlayerActivity.showMorePlayerSettingsModal(focusIndex: Int = 0) {
    val cdnCount = currentStreamInfo?.videoUrls?.size ?: 1
    val items = listOf(
        "切换 CDN 线路  ·  当前线路 ${cdnIndex + 1}/$cdnCount",
        "A-B 区间循环  ·  ${abLoopLabel()}",
        "快进/快退步长  ·  ${authStorage.seekStepSec} 秒",
        "自动跳过片头  ·  ${if (authStorage.skipIntroSec > 0) "${authStorage.skipIntroSec} 秒" else "关闭"}",
        "空降助手（跳过广告）  ·  ${if (authStorage.sponsorBlockEnabled) "开启" else "关闭"}",
        "实时参数面板  ·  ${if (showStatsOverlay) "显示" else "隐藏"}"
    )
    TvDarkModal.showRightSheet(this, "线路与进阶参数", items, initialSelectedIndex = focusIndex) { which ->
        when (which) {
            0 -> {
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
            1 -> toggleAbLoopStep()
            2 -> {
                val step = authStorage.cycleSeekStepSec()
                showNotice("快进/快退步长已设为 ${step} 秒")
            }
            3 -> {
                val sec = authStorage.cycleSkipIntroSec()
                showNotice(if (sec > 0) "已设自动跳过片头 ${sec} 秒" else "已关闭自动跳过片头")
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
        if (which != 0) {
            showMorePlayerSettingsModal(focusIndex = which)
        }
    }
}

internal fun PlayerActivity.showSendDanmakuModal() {
    val cid = cids.getOrNull(currentPartIndex) ?: return
    val presets = listOf("哈哈哈", "666666", "前方高能", "太强了！", "自定义输入…")
    TvDarkModal.showRightSheet(this, "发送弹幕", presets) { which ->
        if (which == presets.lastIndex) {
            TvDarkModal.showTextInput(this, "输入弹幕内容", "", "说点什么吧…", "发送") { text ->
                sendDanmakuNow(cid, text)
            }
        } else {
            sendDanmakuNow(cid, presets[which])
        }
    }
}

internal fun PlayerActivity.sendDanmakuNow(cid: Long, text: String) {
    if (text.isBlank()) return
    val posMs = player?.currentPosition ?: 0L
    val reqSessionGen = partSessionGen
    lifecycleScope.launch {
        val ok = runCatching { biliApi.sendDanmaku(aid, cid, text, posMs) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .getOrDefault(false)
        if (reqSessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
        if (ok) {
            binding.danmakuView.pushLiveDanmaku(
                DanmakuItem(
                    timeSec = posMs / 1000.0,
                    mode = 1,
                    color = 0xFF22D3EE.toInt(),
                    text = text
                )
            )
        }
        showNotice(if (ok) "弹幕已发送: $text" else "发送失败或未登录")
    }
}

internal fun PlayerActivity.showSubtitlePicker(fromQuickMenu: Boolean = false) {
    val tracks = subtitleManager.tracks
    if (tracks.isEmpty()) {
        showNotice("当前视频无可用 CC / AI 字幕")
        return
    }
    val sizeOptionIdx = tracks.size + 1
    val labels = listOf("关闭字幕（仅当前视频）") + tracks.map {
        val tag = if (it.lang.startsWith("ai-", ignoreCase = true)) "[AI] " else "[CC] "
        "$tag${it.langDoc}"
    } + listOf("切换字幕字号  ·  当前 ${authStorage.subtitleTextSizeSp.toInt()} sp")
    val activeIdx = tracks.indexOfFirst { it.lang == subtitleManager.activeTrack?.lang }
var selected = false
    TvDarkModal.showRightSheet(
        context = this,
        title = "选择字幕（全局策略可在设置调整）",
        items = labels,
        initialSelectedIndex = if (activeIdx >= 0) activeIdx + 1 else 0,
        onDismiss = { if (!selected && fromQuickMenu && !isFinishing && !isDestroyed) { lastFocusedQuickMenuBtnId = binding.btnQuickSubtitle.id; setQuickMenuVisible(true) } }
    ) { which ->
      selected = true
        when (which) {
            0 -> {
                subtitleManager.clearActiveTrack()
                binding.tvSubtitle.visibility = View.GONE
                updateMenuLabels()
                showNotice("已关闭当前视频字幕")
            }
            sizeOptionIdx -> {
                val nextSp = authStorage.cycleSubtitleTextSizeSp()
                binding.tvSubtitle.textSize = nextSp
                showNotice("字幕字号已切换为 ${nextSp.toInt()} sp")
            }
            else -> {
                val track = tracks.getOrNull(which - 1) ?: return@showRightSheet
                val reqSessionGen = partSessionGen
                lifecycleScope.launch {
                    val ok = runCatching { subtitleManager.selectTrack(track) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(false)
                    if (reqSessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
                    updateMenuLabels()
                    showNotice(if (ok) "已切换字幕: ${track.langDoc}" else "字幕加载失败")
                }
            }
        }
    }
}

internal fun PlayerActivity.showChapterPicker() {
    val snapshot = chapters.toList()
    if (snapshot.isEmpty()) return
    val labels = snapshot.map { "${formatMs(it.fromSec * 1000L)}  ${it.title}" }
    TvDarkModal.showRightSheet(
        context = this,
        title = "视频章节跳转",
        items = labels
    ) { which ->
        if (isFinishing || isDestroyed) return@showRightSheet
        val ch = snapshot.getOrNull(which) ?: return@showRightSheet
        val targetMs = ch.fromSec * 1000L
        player?.seekTo(targetMs)
        binding.danmakuView.onSeekTo(ch.fromSec.toDouble())
        setQuickMenuVisible(false)
        showNotice("已跳转章节: ${ch.title}")
    }
}

internal suspend fun PlayerActivity.ensureAid(): Long {
    if (aid > 0L) return aid
    if (bvid.isBlank()) return 0L
    val detail = runCatching { biliApi.fetchVideoDetail(bvid) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        .getOrNull() ?: return 0L
    if (detail.aid > 0L) aid = detail.aid
    if (upMid <= 0L && detail.upMid > 0L) upMid = detail.upMid
    return aid
}

internal fun PlayerActivity.showInteractModal() {
    setQuickMenuVisible(false)
    showNotice("正在读取互动状态…")
    val reqSessionGen = partSessionGen
    interactModalJob?.cancel()
    interactModalJob = lifecycleScope.launch {
        val targetAid = ensureAid()
        val st = if (targetAid > 0L) {
            runCatching { biliApi.fetchVideoInteractState(targetAid, upMid) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrDefault(com.bililitetv.model.VideoInteractState())
        } else {
            com.bililitetv.model.VideoInteractState()
        }
        if (reqSessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
        hideCustomController()
        val actions = listOf(
            if (st.liked) "✓ 已点赞" else "点赞",
            if (st.coins > 0) "✓ 已投币(${st.coins})" else "投币",
            "一键三连",
            if (st.favoured) "✓ 已收藏" else "收藏",
            if (st.inToView) "✓ 稍后再看" else "稍后再看",
            if (st.followingUp) "✓ 已关注" else "+ 关注 UP",
            "UP 主空间"
        )
        TvDarkModal.showBottomActionDock(
            context = this@showInteractModal,
            title = "快捷互动",
            subtitle = authorName,
            items = actions
        ) { which ->
            when (which) {
                0 -> lifecycleScope.launch {
                    val nextLike = !st.liked
                    val ok = targetAid > 0L && runCatching { biliApi.likeVideo(targetAid, like = nextLike) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(false)
                    if (!isFinishing && !isDestroyed) {
                        showNotice(
                            when {
                                !ok -> "操作失败或未登录"
                                nextLike -> "点赞成功"
                                else -> "已取消点赞"
                            }
                        )
                    }
                }
                1 -> lifecycleScope.launch {
                    val ok = targetAid > 0L && runCatching { biliApi.coinVideo(targetAid, 1) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(false)
                    if (!isFinishing && !isDestroyed) {
                        showNotice(if (ok) "投币成功" else "投币失败或已投满")
                    }
                }
                2 -> lifecycleScope.launch {
                    val ok = targetAid > 0L && runCatching { biliApi.tripleVideo(targetAid) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(false)
                    if (!isFinishing && !isDestroyed) {
                        showNotice(if (ok) "一键三连成功！" else "三连失败或未登录")
                    }
                }
                3 -> lifecycleScope.launch {
                    val folders = runCatching { biliApi.fetchFavFolders(rid = targetAid) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(emptyList())
                    if (reqSessionGen != partSessionGen || isFinishing || isDestroyed) return@launch
                    if (targetAid <= 0L || folders.isEmpty()) {
                        showNotice("请先登录或创建收藏夹")
                    } else {
                        TvDarkModal.showRightSheet(
                            context = this@showInteractModal,
                            title = "管理收藏夹",
                            subtitle = "按确定键收藏或取消收藏",
                            items = folders.map {
                                if (it.containsVideo) "✓ ${it.title} (${it.mediaCount}) · 已收藏"
                                else "   ${it.title} (${it.mediaCount})"
                            }
                        ) { idx ->
                            val folder = folders[idx]
                            val removing = folder.containsVideo
                            lifecycleScope.launch {
                                val ok = runCatching {
                                    if (removing) {
                                        biliApi.removeVideoFromFavFolder(targetAid, folder.id)
                                    } else {
                                        biliApi.addVideoToFavFolder(targetAid, folder.id)
                                    }
                                }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                                    .getOrDefault(false)
                                if (!isFinishing && !isDestroyed) {
                                    showNotice(
                                        when {
                                            !ok -> "操作失败，请稍后重试"
                                            removing -> "已从「${folder.title}」取消收藏"
                                            else -> "已收藏到「${folder.title}」"
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                4 -> lifecycleScope.launch {
                    val nextInToView = !st.inToView
                    val ok = targetAid > 0L && runCatching {
                        if (nextInToView) {
                            biliApi.addToView(targetAid)
                        } else {
                            biliApi.removeFromToView(targetAid)
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrDefault(false)
                    if (!isFinishing && !isDestroyed) {
                        showNotice(
                            when {
                                !ok -> "操作失败或未登录"
                                nextInToView -> "已加入稍后再看"
                                else -> "已移出稍后再看"
                            }
                        )
                    }
                }
                5 -> lifecycleScope.launch {
                    if (upMid <= 0L) {
                        showNotice("未获取到 UP 主信息")
                    } else {
                        val nextFollow = !st.followingUp
                        val ok = runCatching { biliApi.modifyFollow(upMid, nextFollow) }
                            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                            .getOrDefault(false)
                        if (!isFinishing && !isDestroyed) {
                            showNotice(
                                when {
                                    !ok -> "操作失败或未登录"
                                    nextFollow -> "已关注 $authorName"
                                    else -> "已取消关注 $authorName"
                                }
                            )
                        }
                    }
                }
                6 -> {
                    if (upMid <= 0L) {
                        showNotice("未获取到 UP 主信息")
                    } else {
                        player?.pause()
                        setQuickMenuVisible(false)
                        startActivity(
                            Intent(this@showInteractModal, SpaceActivity::class.java).apply {
                                putExtra(SpaceActivity.EXTRA_MID, upMid)
                                putExtra(SpaceActivity.EXTRA_NAME, authorName)
                            }
                        )
                    }
                }
            }
        }
    }
}

internal fun PlayerActivity.showAudioTrackPicker() {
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
    TvDarkModal.showRightSheet(
        context = this,
        title = "选择音轨",
        items = labels,
        initialSelectedIndex = activeAudioTrackIndex.coerceIn(0, tracks.lastIndex)
    ) { which ->
        if (which != activeAudioTrackIndex) {
            activeAudioTrackIndex = which
            usingFallbackAudio = false
            val resumeMs = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
            val wasPlaying = player?.isPlaying ?: true
            setQuickMenuVisible(false)
            updateMenuLabels()
            startExoPlayback(info, resumeSec = 0, resumeMsOverride = resumeMs, autoPlay = wasPlaying)
            showNotice("已切换音轨: ${tracks[which].label}")
        }
    }
}

internal fun PlayerActivity.showDanmakuSettingsModal(focusIndex: Int = 0) {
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
    TvDarkModal.showRightSheet(
        context = this,
        title = "弹幕详细设置（即时生效）",
        items = items,
        initialSelectedIndex = focusIndex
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
        showDanmakuSettingsModal(focusIndex = which)
    }
}
