package com.bililitetv.ui

import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import coil.load
import com.bililitetv.BiliApp
import com.bililitetv.R
import com.bililitetv.model.CommentItem
import com.bililitetv.model.VideoItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
private val END_TIME_FMT = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
}
private val reusableEndDate = Date()

/**
 * Player HUD, custom controller, progress-tracking seek preview, center feedback,
 * comment sidebar, related shelf, and up-next overlays.
 */

internal fun PlayerActivity.closeOtherOverlays(target: PlayerActivity.PlayerOverlay) {
    activeOverlay = target
    if (target != PlayerActivity.PlayerOverlay.CONTROLLER) hideCustomController()
    if (target != PlayerActivity.PlayerOverlay.QUICK_MENU && binding.layoutQuickMenu.visibility == View.VISIBLE) {
        binding.layoutQuickMenu.animate().cancel()
        binding.layoutQuickMenu.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.layoutQuickMenu.visibility = View.GONE
        binding.layoutQuickMenu.translationX = 0f
        binding.layoutTopHud.visibility = View.GONE
    }
    if (target != PlayerActivity.PlayerOverlay.COMMENTS && binding.layoutCommentSidebar.visibility == View.VISIBLE) {
        binding.layoutCommentSidebar.visibility = View.GONE
    }
    if (target != PlayerActivity.PlayerOverlay.RELATED && binding.layoutRelatedShelf.visibility == View.VISIBLE) {
        binding.layoutRelatedShelf.visibility = View.GONE
    }
}

internal fun PlayerActivity.setQuickMenuVisible(visible: Boolean) {
    binding.layoutQuickMenu.animate().cancel()
    if (visible) {
        closeOtherOverlays(PlayerActivity.PlayerOverlay.QUICK_MENU)
        updateMenuLabels()
        updatePlayerEndTime()
        binding.layoutQuickMenu.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.layoutQuickMenu.visibility = View.VISIBLE
        binding.layoutQuickMenu.alpha = 0f
        binding.layoutQuickMenu.translationX = 48f
        binding.layoutQuickMenu.animate().alpha(1f).translationX(0f).setDuration(180L).start()
        binding.layoutTopHud.visibility = View.VISIBLE
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        updatePlayerBackgroundFocus()
        val targetBtn = if (lastFocusedQuickMenuBtnId != View.NO_ID) {
            binding.layoutQuickMenu.findViewById<View>(lastFocusedQuickMenuBtnId)
                ?.takeIf { it.visibility == View.VISIBLE && it.isFocusable }
        } else null
        val focusTarget = targetBtn ?: binding.btnQuickQuality
        focusTarget.requestFocus()
        binding.layoutQuickMenu.post {
            if (!isFinishing && !isDestroyed && binding.layoutQuickMenu.visibility == View.VISIBLE && !binding.layoutQuickMenu.hasFocus()) {
                focusTarget.requestFocus()
            }
        }
    } else {
        val cur = currentFocus
        if (cur != null && binding.layoutQuickMenu.findViewById<View>(cur.id) != null && cur.id != View.NO_ID) {
            lastFocusedQuickMenuBtnId = cur.id
        }
        binding.layoutQuickMenu.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (activeOverlay == PlayerActivity.PlayerOverlay.QUICK_MENU) {
            activeOverlay = PlayerActivity.PlayerOverlay.NONE
        }
        binding.layoutTopHud.visibility = View.GONE
        if (binding.layoutQuickMenu.visibility == View.VISIBLE) {
            binding.layoutQuickMenu.animate()
                .alpha(0f)
                .translationX(48f)
                .setDuration(140L)
                .withEndAction {
                    if (isFinishing || isDestroyed) return@withEndAction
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

internal fun PlayerActivity.setCommentSidebarVisible(visible: Boolean) {
    if (visible) closeOtherOverlays(PlayerActivity.PlayerOverlay.COMMENTS)
    else if (activeOverlay == PlayerActivity.PlayerOverlay.COMMENTS) activeOverlay = PlayerActivity.PlayerOverlay.NONE
    binding.layoutCommentSidebar.visibility = if (visible) View.VISIBLE else View.GONE
    if (visible) {
        binding.btnCommentSort.requestFocus()
    }
    updatePlayerBackgroundFocus()
}

internal fun PlayerActivity.toggleCommentSidebar() {
    val show = binding.layoutCommentSidebar.visibility != View.VISIBLE
    if (!show) {
        setCommentSidebarVisible(false)
        return
    }
    setCommentSidebarVisible(true)
    loadPlayerSidebarComments(reset = true, closeIfEmpty = true)
}

internal fun PlayerActivity.showSidebarSubReplies(comment: CommentItem) {
    if (aid <= 0L) return
    if (comment.images.isNotEmpty() && comment.replyCount <= 0) {
        ImagePreviewDialog.show(this, comment.images)
        return
    }
    CommentThreadDialog.show(this, biliApi, aid, comment) { sec ->
        val targetMs = sec * 1000L
        player?.seekTo(targetMs)
        binding.danmakuView.onSeekTo(sec.toDouble())
        setCommentSidebarVisible(false)
        showCustomController()
    }
}

internal fun PlayerActivity.showNotice(text: String) {
    binding.tvSponsorNotice.text = text
    binding.tvSponsorNotice.animate().cancel()
    binding.tvSponsorNotice.removeCallbacks(hideNoticeRunnable)
    binding.tvSponsorNotice.visibility = View.VISIBLE
    binding.tvSponsorNotice.alpha = 0f
    binding.tvSponsorNotice.animate().alpha(1f).setDuration(160L).start()
    binding.tvSponsorNotice.postDelayed(hideNoticeRunnable, 2500L)
}

internal fun PlayerActivity.showCenterFeedback(isPlaying: Boolean) {
    val iv = binding.ivCenterStateFeedback
    iv.animate().cancel()
    iv.setImageResource(if (isPlaying) R.drawable.ic_tv_play else R.drawable.ic_tv_pause)
    iv.visibility = View.VISIBLE
    iv.alpha = 0.95f
    iv.scaleX = 0.85f
    iv.scaleY = 0.85f
    iv.animate()
        .scaleX(1.0f)
        .scaleY(1.0f)
        .setDuration(120L)
        .withEndAction {
            iv.animate()
                .alpha(0f)
                .setStartDelay(380L)
                .setDuration(220L)
                .withEndAction { iv.visibility = View.GONE }
                .start()
        }
        .start()
}

internal fun PlayerActivity.updatePlayerEndTime() {
    val exo = player
    val dur = exo?.duration ?: 0L
    if (dur <= 0L) {
        binding.tvPlayerEndTime.visibility = View.GONE
        return
    }
    val pos = if (isScrubbing) scrubTargetMs else (exo?.currentPosition ?: 0L).coerceAtLeast(0L)
    val speed = speedSteps.getOrElse(speedIndex) { 1.0f }.coerceAtLeast(0.25f)
    val remRealMs = ((dur - pos).coerceAtLeast(0L) / speed).toLong()
    reusableEndDate.time = System.currentTimeMillis() + remRealMs
    val endStr = END_TIME_FMT.get()?.format(reusableEndDate).orEmpty()
    binding.tvPlayerEndTime.text = "预计 $endStr 播完"
    binding.tvPlayerEndTime.visibility = View.VISIBLE
}

internal fun PlayerActivity.isCustomControllerVisible(): Boolean =
    binding.layoutCustomController.visibility == View.VISIBLE

internal fun PlayerActivity.setCtrlQuickBarFocusable(focusable: Boolean) {
    if (focusable) {
        binding.layoutCtrlQuickBar.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    } else {
        if (isFocusInCtrlQuickBar()) {
            currentFocus?.id?.takeIf { it != View.NO_ID }?.let { lastFocusedCtrlBtnId = it }
        }
        binding.layoutCtrlQuickBar.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (isFocusInCtrlQuickBar()) {
            currentFocus?.clearFocus()
        }
        binding.tvCtrlFocusHint.visibility = View.INVISIBLE
    }
}

internal fun PlayerActivity.showCustomController() {
    binding.pbMiniProgress.visibility = View.GONE
    updateCustomControllerProgress()
    binding.layoutCustomController.animate().cancel()
    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
    val wasVisible = binding.layoutCustomController.visibility == View.VISIBLE
    if (binding.layoutCustomController.visibility != View.VISIBLE) {
        // Keep quick bar non-focusable on passive show (OK pause/play, Left/Right seek, first Down)
        // so Android ViewRootImpl does not auto-focus btnCtrlQuality on layout.
        setCtrlQuickBarFocusable(false)
        binding.layoutCustomController.visibility = View.VISIBLE
        binding.layoutCustomController.alpha = 0f
        binding.layoutCustomController.animate().alpha(1f).setDuration(150L).start()
    } else {
        binding.layoutCustomController.alpha = 1f
    }
    if (!wasVisible) {
        binding.tvSubtitle.animate().cancel()
        binding.tvSubtitle.animate().translationY(-76f * resources.displayMetrics.density).setDuration(150L).start()
    }
    if (player?.isPlaying != false && !isScrubbing) {
        binding.layoutCustomController.postDelayed(hideControllerRunnable, 3600L)
    }
}

internal fun PlayerActivity.hideCustomController() {
    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
    binding.layoutCustomController.removeCallbacks(hideQuickBarIdleRunnable)
    setCtrlQuickBarFocusable(false)
    if (activeOverlay == PlayerActivity.PlayerOverlay.NONE && binding.layoutTopHud.visibility == View.VISIBLE) {
        binding.layoutTopHud.removeCallbacks(hideHudRunnable)
        binding.layoutTopHud.visibility = View.GONE
    }
    binding.tvSubtitle.animate().cancel()
    binding.tvSubtitle.animate().translationY(0f).setDuration(180L).start()
    if (binding.layoutCustomController.visibility != View.VISIBLE) return
    binding.layoutCustomController.animate().cancel()
    binding.layoutCustomController.animate()
        .alpha(0f)
        .setDuration(180L)
        .withEndAction { binding.layoutCustomController.visibility = View.GONE }
        .start()
}

internal fun PlayerActivity.updateCustomControllerProgress() {
    val exo = player ?: return
    val pos = if (isScrubbing) scrubTargetMs else exo.currentPosition.coerceAtLeast(0L)
    val dur = exo.duration.coerceAtLeast(0L)
    val buf = exo.bufferedPosition.coerceAtLeast(0L)
    binding.tvCtrlPlayState.text = if (exo.isPlaying) "❚❚" else "▶"
    binding.tvCtrlCurrentTime.text = formatMs(pos)
    binding.tvCtrlDuration.text = formatMs(dur)
    updatePlayerEndTime()
    if (dur > 0L) {
        val prog1000 = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
        val buf1000 = ((buf * 1000L) / dur).toInt().coerceIn(0, 1000)
        binding.pbCtrlProgress.progress = prog1000
        binding.pbCtrlProgress.secondaryProgress = buf1000
        binding.pbMiniProgress.progress = prog1000
        binding.pbMiniProgress.secondaryProgress = buf1000
        binding.pbCtrlProgress.setSkipSegments(sponsorSegments, dur / 1000.0)
        maybeRefreshHeatmapCurve()
        if (abLoopStartMs >= 0L && dur > 0L) {
            val sf = abLoopStartMs.toFloat() / dur.toFloat()
            val ef = if (abLoopEndMs > abLoopStartMs) abLoopEndMs.toFloat() / dur.toFloat() else null
            binding.pbCtrlProgress.setAbLoopRange(sf, ef)
        } else {
            binding.pbCtrlProgress.setAbLoopRange(null, null)
        }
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
            if (!authStorage.showChapterMarkersEnabled || chapters.isEmpty()) {
                binding.pbCtrlProgress.setChapterFractions(emptyList())
            }
            binding.tvCtrlChapter.visibility = View.GONE
        }
    } else {
        binding.pbCtrlProgress.progress = 0
        binding.pbCtrlProgress.secondaryProgress = 0
        binding.tvCtrlChapter.visibility = View.GONE
    }
}

internal fun PlayerActivity.hideTopHudDelayed() {
    binding.layoutTopHud.removeCallbacks(hideHudRunnable)
    binding.layoutTopHud.postDelayed(hideHudRunnable, 3800L)
}

internal fun PlayerActivity.showSeekPreview(targetMs: Long, deltaLabel: String) {
    val label = "${formatMs(targetMs)}  ($deltaLabel)"
    binding.tvSeekTime.text = label
    val targetSec = (targetMs / 1000L).toInt()
    val ch = chapters.lastOrNull { targetSec >= it.fromSec }
    if (ch != null) {
        binding.tvSeekChapter.text = ch.title
        binding.tvSeekChapter.visibility = View.VISIBLE
    } else {
        binding.tvSeekChapter.visibility = View.GONE
    }
    binding.layoutSeekPreview.visibility = View.VISIBLE
    binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
    binding.layoutSeekPreview.postDelayed(hideSeekPreviewRunnable, 1600L)

    // Smoothly track the progress bar thumb horizontally
    val dur = (player?.duration ?: 0L).coerceAtLeast(1L)
    val frac = (targetMs.toFloat() / dur.toFloat()).coerceIn(0f, 1f)
    val rootW = binding.root.width
    if (rootW > 0) {
        val bar = binding.pbCtrlProgress
        val barLeft = if (bar.width > 0) bar.left.toFloat() + 36f * resources.displayMetrics.density else 110f * resources.displayMetrics.density
        val barW = if (bar.width > 0) bar.width.toFloat() else (rootW - 220f * resources.displayMetrics.density)
        val previewW = if (binding.layoutSeekPreview.width > 0) binding.layoutSeekPreview.width.toFloat() else 224f * resources.displayMetrics.density
        val marginPx = 28f * resources.displayMetrics.density
        val desiredX = barLeft + barW * frac - previewW / 2f
        binding.layoutSeekPreview.translationX = desiredX.coerceIn(marginPx, (rootW - previewW - marginPx).coerceAtLeast(marginPx))
    }

    val reqGen = partSessionGen
    seekPreviewJob?.cancel()
    seekPreviewJob = lifecycleScope.launch {
        delay(60L)
        val bmp = try {
            videoshotPreviewer.getFrameAt(targetSec)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (reqGen != partSessionGen || isFinishing || isDestroyed) return@launch
        if (bmp != null && !bmp.isRecycled) {
            binding.ivSeekThumb.visibility = View.VISIBLE
            binding.ivSeekThumb.setImageBitmap(bmp)
        } else {
            binding.ivSeekThumb.visibility = View.GONE
        }
    }
}

internal fun PlayerActivity.loadPlayerSidebarComments(reset: Boolean = true, closeIfEmpty: Boolean = false) {
    if (!reset && (sidebarCommentsLoading || sidebarCommentsEnd)) return
    commentsLoadJob?.cancel()
    sidebarCommentsLoading = true
    if (reset) {
        sidebarCommentCursor = 0
        sidebarCommentsEnd = false
        if (sidebarCommentAdapter.itemCount == 0) {
            binding.tvPlayerCommentsStatus.text = "正在加载评论…"
            binding.tvPlayerCommentsStatus.visibility = View.VISIBLE
        }
    }
    val reqGen = partSessionGen
    val reqBvid = bvid
    val reqCursor = sidebarCommentCursor
    val reqSort = commentSortMode
    var myJob: kotlinx.coroutines.Job? = null
    myJob = lifecycleScope.launch {
        try {
            val targetAid = ensureAid()
            val res = if (targetAid > 0L) {
                try {
                    biliApi.fetchCommentsPage(targetAid, reqCursor, sortMode = reqSort)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            } else null
            if (isFinishing || isDestroyed) return@launch
            if (reqGen != partSessionGen || reqBvid != bvid || reqSort != commentSortMode) {
                return@launch
            }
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
                    binding.tvPlayerCommentsStatus.visibility = View.GONE
                    binding.rvPlayerComments.post {
                        if (isFinishing || isDestroyed || binding.layoutCommentSidebar.visibility != View.VISIBLE) return@post
                        binding.rvPlayerComments.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                            ?: binding.rvPlayerComments.requestFocus()
                    }
                } else {
                    binding.tvPlayerCommentsStatus.text = "暂无评论"
                    binding.tvPlayerCommentsStatus.visibility = View.VISIBLE
                    if (closeIfEmpty) setCommentSidebarVisible(false)
                    showNotice("暂无评论或评论区已关闭")
                }
            } else if (items.isNotEmpty()) {
                sidebarCommentAdapter.append(items)
            }
        } finally {
            if (commentsLoadJob === myJob) {
                sidebarCommentsLoading = false
            }
        }
    }
    commentsLoadJob = myJob
}

internal fun PlayerActivity.showChannelBackdrop(coverUrl: String) {
    binding.ivChannelBackdrop.animate().cancel()
    binding.ivChannelBackdrop.alpha = 1f
    binding.ivChannelBackdrop.visibility = View.VISIBLE
    binding.ivChannelBackdrop.load(coverUrl) { crossfade(false) }
}

internal fun PlayerActivity.hideChannelBackdrop() {
    if (binding.ivChannelBackdrop.visibility != View.VISIBLE) return
    binding.ivChannelBackdrop.animate()
        .alpha(0f)
        .setDuration(220L)
        .withEndAction { binding.ivChannelBackdrop.visibility = View.GONE }
        .start()
}

internal fun PlayerActivity.setRelatedShelfVisible(visible: Boolean) {
    if (visible) {
        closeOtherOverlays(PlayerActivity.PlayerOverlay.RELATED)
        binding.pbMiniProgress.visibility = View.GONE
    } else if (activeOverlay == PlayerActivity.PlayerOverlay.RELATED) {
        activeOverlay = PlayerActivity.PlayerOverlay.NONE
    }
    binding.layoutRelatedShelf.visibility = if (visible) View.VISIBLE else View.GONE
    binding.btnShelfTabRelated.text = if (isTvChannelMode) "随心看节目单" else "相关推荐"
    binding.btnShelfTabEpisodes.visibility = if (cids.size > 1) View.VISIBLE else View.GONE
    binding.btnShelfTabUpVideos.visibility = if (upMid > 0L) View.VISIBLE else View.GONE
    if (visible) {
        if (shelfTabMode == 1 && cids.size <= 1) shelfTabMode = 0
        if (shelfTabMode == 2 && upMid <= 0L) shelfTabMode = 0
        refreshRelatedShelfContent()
        val focusIdx = if (isTvChannelMode && shelfTabMode == 0) {
            val (win, curIdx) = BiliApp.tvChannelFeed.snapshotWindow()
            if (win.isNotEmpty()) (curIdx + 1).coerceAtMost(win.lastIndex).coerceAtLeast(0) else 0
        } else 0
        binding.rvPlayerRelated.post {
            if (isFinishing || isDestroyed || binding.layoutRelatedShelf.visibility != View.VISIBLE) return@post
            if (miniRelatedAdapter.itemCount > 0) {
                binding.rvPlayerRelated.scrollToPosition(focusIdx)
                binding.rvPlayerRelated.findViewHolderForAdapterPosition(focusIdx)?.itemView?.requestFocus()
                    ?: binding.rvPlayerRelated.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    ?: activeShelfTabButton().requestFocus()
            } else {
                activeShelfTabButton().requestFocus()
            }
        }
    }
    updatePlayerBackgroundFocus()
}

internal fun PlayerActivity.refreshRelatedShelfContent() {
    binding.btnShelfTabRelated.isSelected = shelfTabMode == 0
    binding.btnShelfTabEpisodes.isSelected = shelfTabMode == 1
    binding.btnShelfTabUpVideos.isSelected = shelfTabMode == 2
    val targetList: List<VideoItem> = when {
        shelfTabMode == 1 && cids.size > 1 -> {
            val fallbackCover = currentCoverUrl
            cids.mapIndexed { idx, cidVal ->
                val prefix = if (idx == currentPartIndex) "播放中 · " else "P${idx + 1} · "
                val epCover = partCovers.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: fallbackCover
                VideoItem(
                    bvid = bvids.getOrNull(idx) ?: bvid,
                    aid = aids.getOrNull(idx) ?: aid,
                    cid = cidVal,
                    title = "$prefix${partTitles.getOrNull(idx).orEmpty().ifBlank { "第 ${idx + 1} 集" }}",
                    coverUrl = epCover,
                    author = authorName,
                    durationSec = 0,
                    viewCount = 0L
                )
            }
        }
        shelfTabMode == 2 -> upMoreVideos
        else -> {
            if (isTvChannelMode) {
                val (win, curIdx) = BiliApp.tvChannelFeed.snapshotWindow()
                val tagged = win.mapIndexed { idx, item ->
                    if (idx == curIdx) item.copy(title = "播放中 · ${item.title}") else item
                }
                tagged.ifEmpty { relatedVideos }
            } else {
                relatedVideos
            }
        }
    }
    if (targetList.isEmpty()) {
        binding.tvShelfEmpty.text = when (shelfTabMode) {
            2 -> if (upMoreVideosMid == upMid) "该 UP 主暂无更多视频" else "正在加载 UP 主更多视频…"
            1 -> "当前视频仅 1 集"
            else -> "正在加载相关推荐…"
        }
        binding.tvShelfEmpty.visibility = View.VISIBLE
    } else {
        binding.tvShelfEmpty.visibility = View.GONE
    }
    val renderKey = "$bvid|$shelfTabMode|$currentPartIndex|${targetList.size}|${targetList.firstOrNull()?.bvid.orEmpty()}|${currentCoverUrl.hashCode()}|${targetList.firstOrNull()?.coverUrl.orEmpty().hashCode()}"
    if (renderKey == lastShelfRenderKey && miniRelatedAdapter.itemCount == targetList.size) {
        return
    }
    lastShelfRenderKey = renderKey
    miniRelatedAdapter.submit(targetList)
}

@OptIn(UnstableApi::class)
internal fun PlayerActivity.updateUpNextCountdown(exo: ExoPlayer) {
    if (!authStorage.upNextCountdownEnabled || upNextDismissedForCurrent || isAudioOnlyMode) return
    if (binding.layoutRelatedShelf.visibility == View.VISIBLE ||
        binding.layoutCommentSidebar.visibility == View.VISIBLE ||
        binding.layoutQuickMenu.visibility == View.VISIBLE ||
        isCustomControllerVisible() ||
        isFocusInCtrlQuickBar()
    ) {
        hideUpNextOverlay()
        return
    }
    if (authStorage.playEndMode != 0 && currentPartIndex + 1 >= cids.size) return
    val dur = exo.duration
    if (dur <= 15_000L || !exo.isPlaying) {
        hideUpNextOverlay()
        return
    }
    val remSec = ((dur - exo.currentPosition) / 1000L).toInt()
    if (remSec in 1..8) {
        if (remSec == lastUpNextSecShown) return
        lastUpNextSecShown = remSec
        val nextTitle: String
        val nextCover: String
        if (currentPartIndex + 1 < cids.size) {
            nextTitle = partTitles.getOrNull(currentPartIndex + 1).orEmpty().ifBlank { "下一 P (P${currentPartIndex + 2})" }
            nextCover = partCovers.getOrNull(currentPartIndex + 1)?.takeIf { it.isNotBlank() } ?: currentCoverUrl
        } else {
            val nextItem = if (isTvChannelMode) {
                val (win, curIdx) = BiliApp.tvChannelFeed.snapshotWindow()
                win.getOrNull(curIdx + 1) ?: relatedVideos.firstOrNull()
            } else {
                relatedVideos.firstOrNull()
            } ?: return
            nextTitle = nextItem.title
            nextCover = nextItem.coverUrl
        }
        binding.tvUpNextCountdown.text = "${remSec}s 后连播 · 返回取消"
        binding.pbUpNextCountdown.max = 8
        binding.pbUpNextCountdown.progress = remSec.coerceIn(0, 8)
        binding.tvUpNextTitle.text = nextTitle
        if (binding.layoutUpNextOverlay.visibility != View.VISIBLE) {
            if (nextCover.isNotBlank()) binding.ivUpNextCover.load(nextCover)
            binding.layoutUpNextOverlay.visibility = View.VISIBLE
        }
    } else if (binding.layoutUpNextOverlay.visibility == View.VISIBLE && remSec > 9) {
        hideUpNextOverlay()
    }
}

internal fun PlayerActivity.hideUpNextOverlay() {
    lastUpNextSecShown = -1
    if (binding.layoutUpNextOverlay.visibility == View.VISIBLE) {
        binding.layoutUpNextOverlay.visibility = View.GONE
    }
}
