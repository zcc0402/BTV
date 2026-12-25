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

/**
 * Player HUD, custom controller, seek preview, comment sidebar, related shelf, and up-next overlays.
 */

internal fun PlayerActivity.closeOtherOverlays(target: PlayerActivity.PlayerOverlay) {
    activeOverlay = target
    if (target != PlayerActivity.PlayerOverlay.CONTROLLER) hideCustomController()
    if (target != PlayerActivity.PlayerOverlay.QUICK_MENU && binding.layoutQuickMenu.visibility == View.VISIBLE) {
        binding.layoutQuickMenu.animate().cancel()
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

internal fun PlayerActivity.setCommentSidebarVisible(visible: Boolean) {
    if (visible) closeOtherOverlays(PlayerActivity.PlayerOverlay.COMMENTS)
    else if (activeOverlay == PlayerActivity.PlayerOverlay.COMMENTS) activeOverlay = PlayerActivity.PlayerOverlay.NONE
    binding.layoutCommentSidebar.visibility = if (visible) View.VISIBLE else View.GONE
    updatePlayerBackgroundFocus()
}

internal fun PlayerActivity.toggleCommentSidebar() {
    val show = binding.layoutCommentSidebar.visibility != View.VISIBLE
    if (!show) {
        setCommentSidebarVisible(false)
        return
    }
    setQuickMenuVisible(false)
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

internal fun PlayerActivity.isCustomControllerVisible(): Boolean =
    binding.layoutCustomController.visibility == View.VISIBLE

internal fun PlayerActivity.showCustomController() {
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

internal fun PlayerActivity.hideCustomController() {
    binding.layoutCustomController.removeCallbacks(hideControllerRunnable)
    if (binding.layoutCustomController.visibility != View.VISIBLE) return
    binding.layoutCustomController.animate()
        .alpha(0f)
        .setDuration(180L)
        .withEndAction { binding.layoutCustomController.visibility = View.GONE }
        .start()
}

internal fun PlayerActivity.updateCustomControllerProgress() {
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
            binding.pbCtrlProgress.setChapterFractions(emptyList())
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
    binding.layoutTopHud.postDelayed(hideHudRunnable, 3500L)
}

internal fun PlayerActivity.showSeekPreview(targetMs: Long, actionLabel: String) {
    val label = "$actionLabel → ${formatMs(targetMs)}"
    binding.tvSeekTime.text = label
    binding.layoutSeekPreview.visibility = View.VISIBLE
    binding.layoutSeekPreview.removeCallbacks(hideSeekPreviewRunnable)
    binding.layoutSeekPreview.postDelayed(hideSeekPreviewRunnable, 2200L)

    seekPreviewJob?.cancel()
    seekPreviewJob = lifecycleScope.launch {
        delay(80L)
        val bmp = videoshotPreviewer.getFrameAt((targetMs / 1000L).toInt())
        if (bmp != null) {
            binding.ivSeekThumb.visibility = View.VISIBLE
            binding.ivSeekThumb.setImageBitmap(bmp)
        } else {
            binding.ivSeekThumb.visibility = View.GONE
        }
    }
}

internal fun PlayerActivity.loadPlayerSidebarComments(reset: Boolean = true, closeIfEmpty: Boolean = false) {
    if (sidebarCommentsLoading || (!reset && sidebarCommentsEnd)) return
    sidebarCommentsLoading = true
    if (reset) {
        sidebarCommentCursor = 0
        sidebarCommentsEnd = false
    }
    commentsLoadJob?.cancel()
    commentsLoadJob = lifecycleScope.launch {
        val targetAid = ensureAid()
        val res = if (targetAid > 0L) {
            runCatching { biliApi.fetchCommentsPage(targetAid, sidebarCommentCursor, sortMode = commentSortMode) }
                .getOrNull()
        } else null
        if (aid != targetAid && targetAid > 0L) {
            sidebarCommentsLoading = false
            return@launch
        }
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

internal fun PlayerActivity.refreshRelatedShelfContent() {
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

internal fun PlayerActivity.updateUpNextCountdown(exo: ExoPlayer) {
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

internal fun PlayerActivity.hideUpNextOverlay() {
    lastUpNextSecShown = -1
    if (binding.layoutUpNextOverlay.visibility == View.VISIBLE) {
        binding.layoutUpNextOverlay.visibility = View.GONE
    }
}
