package com.bililitetv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.request.CachePolicy
import com.bililitetv.databinding.ItemVideoCardBinding
import com.bililitetv.model.VideoItem
import com.bililitetv.util.ImageUrlOptimizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VideoCardAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onLongClick: (VideoItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {},
    private val onItemFocused: (VideoItem) -> Unit = {},
    private val onRequestHoverPreview: ((VideoItem, (List<Bitmap>) -> Unit) -> Unit)? = null
) : RecyclerView.Adapter<VideoCardAdapter.VideoViewHolder>() {

    companion object {
        private const val PAYLOAD_WATCH_PROGRESS = "watch_progress"
        const val COVER_WIDTH = 480
        const val COVER_HEIGHT = 270
        private val FOCUS_INTERPOLATOR = android.view.animation.DecelerateInterpolator(1.5f)
        private val OVAL_OUTLINE_PROVIDER = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        private val DATE_FMT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        }
        private val FALLBACK_AVATAR_COLORS = intArrayOf(
            Color.parseColor("#3A6EA5"),
            Color.parseColor("#4B8B7B"),
            Color.parseColor("#7C65A9"),
            Color.parseColor("#B57354"),
            Color.parseColor("#4E7D96"),
            Color.parseColor("#9C637C"),
            Color.parseColor("#6B8E55"),
            Color.parseColor("#8A7254")
        )
    }

    private val items = mutableListOf<VideoItem>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long =
        items.getOrNull(position)?.bvid?.hashCode()?.toLong() ?: position.toLong()

    fun currentItems(): List<VideoItem> = items.toList()

    fun indexOfBvid(bvid: String): Int = items.indexOfFirst { it.bvid == bvid }

    fun submitNewList(newItems: List<VideoItem>) {
        // Fast path for tab switches: when lists are disjoint or one is empty,
        // skip synchronous O(N*M) DiffUtil and do a single clean ViewHolder rebind pass.
        if (items.isEmpty() || newItems.isEmpty()) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
            return
        }
        val oldIds = items.mapTo(HashSet(items.size)) { it.bvid }
        val overlap = newItems.count { it.bvid in oldIds }
        if (overlap == 0) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
            return
        }
        val oldList = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition].bvid == newItems[newItemPosition].bvid
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition] == newItems[newItemPosition]
        })
        items.clear()
        items.addAll(newItems)
        diff.dispatchUpdatesTo(this)
    }

    fun appendItems(moreItems: List<VideoItem>) {
        if (moreItems.isEmpty()) return
        val existingBvids = items.mapTo(HashSet()) { it.bvid }
        val filtered = moreItems.filter { existingBvids.add(it.bvid) }
        if (filtered.isEmpty()) return
        val start = items.size
        items.addAll(filtered)
        notifyItemRangeInserted(start, filtered.size)
    }

    fun removeByBvid(bvid: String) {
        val idx = items.indexOfFirst { it.bvid == bvid }
        if (idx >= 0) {
            items.removeAt(idx)
            notifyItemRemoved(idx)
        }
    }

    fun removeByUpMid(upMid: Long) {
        if (upMid <= 0L) return
        val filtered = items.filterNot { it.upMid == upMid }
        if (filtered.size != items.size) submitNewList(filtered)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemVideoCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        val radiusPx = 14f * parent.resources.displayMetrics.density
        binding.thumbContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.thumbContainer.clipToOutline = true
        // Hardware-accelerated oval clipping eliminates CPU CircleCropTransformation bitmap copies
        binding.ivAvatar.outlineProvider = OVAL_OUTLINE_PROVIDER
        binding.ivAvatar.clipToOutline = true
        return VideoViewHolder(binding)
    }

    fun syncWatchProgress() {
        items.forEachIndexed { idx, item ->
            val snap = com.bililitetv.util.WatchProgressStore.get(item.bvid) ?: return@forEachIndexed
            val nextProg = snap.progressSec
            val nextDur = if (item.durationSec > 0) item.durationSec else snap.durationSec
            if (item.progressSec != nextProg || item.durationSec != nextDur) {
                items[idx] = item.copy(progressSec = nextProg, durationSec = nextDur)
                notifyItemChanged(idx, PAYLOAD_WATCH_PROGRESS)
            }
        }
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(items[position])
        if (position >= items.size - 6) {
            onNearEnd()
        }
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_WATCH_PROGRESS)) {
            holder.bindWatchProgress(items[position])
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onViewRecycled(holder: VideoViewHolder) {
        holder.onRecycled()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    inner class VideoViewHolder(
        private val binding: ItemVideoCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var previewFrames: List<Bitmap> = emptyList()
        private var previewFrameIdx = 0
        private var previewActive = false
        private var previewBoundBvid = ""
        private var titleExpandRunnable: Runnable? = null
        private var titleScrollAnimator: android.animation.Animator? = null

        private fun resetTitlePresentation(largeFont: Boolean) {
            titleExpandRunnable?.let { binding.root.removeCallbacks(it) }
            titleExpandRunnable = null
            titleScrollAnimator?.cancel()
            titleScrollAnimator = null
            binding.tvTitle.scrollTo(0, 0)
            binding.tvTitle.isVerticalFadingEdgeEnabled = false
            binding.tvTitle.maxLines = 2
            binding.tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
            val fixedH = ((if (largeFont) 46 else 38) * binding.root.resources.displayMetrics.density).toInt()
            if (binding.tvTitle.layoutParams.height != fixedH) {
                binding.tvTitle.layoutParams = binding.tvTitle.layoutParams.apply { height = fixedH }
            }
        }
        private var hoverStartRunnable: Runnable? = null
        private var frameCycleRunnable: Runnable? = null

        fun onRecycled() {
            stopHoverPreview(null)
            titleExpandRunnable?.let { binding.root.removeCallbacks(it) }
            titleExpandRunnable = null
            titleScrollAnimator?.cancel()
            titleScrollAnimator = null
            binding.root.animate().cancel()
            binding.ivCover.dispose()
            binding.ivAvatar.dispose()
        }

        fun stopHoverPreview(restoreCoverUrl: String?) {
            hoverStartRunnable?.let { binding.root.removeCallbacks(it) }
            frameCycleRunnable?.let { binding.root.removeCallbacks(it) }
            hoverStartRunnable = null
            frameCycleRunnable = null
            val wasActive = previewActive
            previewActive = false
            previewFrames = emptyList()
            previewFrameIdx = 0
            binding.tvPreviewBadge.visibility = View.GONE
            if (wasActive && !restoreCoverUrl.isNullOrBlank()) {
                binding.ivCover.load(ImageUrlOptimizer.forCardCover(restoreCoverUrl)) {
                    size(COVER_WIDTH, COVER_HEIGHT)
                    allowRgb565(true)
                    crossfade(false)
                }
            }
        }

        private fun startHoverPreview(item: VideoItem) {
            val provider = onRequestHoverPreview ?: return
            if (item.bvid.isBlank() || item.roomId > 0L) return
            val targetBvid = item.bvid
            val startTask = Runnable {
                if (!binding.root.hasFocus() || previewBoundBvid != targetBvid) return@Runnable
                provider(item) { frames ->
                    if (!binding.root.hasFocus() || previewBoundBvid != targetBvid || frames.isEmpty()) return@provider
                    previewFrames = frames
                    previewFrameIdx = 0
                    previewActive = true
                    binding.tvPreviewBadge.visibility = View.VISIBLE
                    val cycle = object : Runnable {
                        override fun run() {
                            if (!binding.root.hasFocus() || previewBoundBvid != targetBvid || previewFrames.isEmpty()) return
                            binding.ivCover.setImageBitmap(previewFrames[previewFrameIdx % previewFrames.size])
                            previewFrameIdx++
                            binding.root.postDelayed(this, 850L)
                        }
                    }
                    frameCycleRunnable = cycle
                    binding.root.post(cycle)
                }
            }
            hoverStartRunnable = startTask
            binding.root.postDelayed(startTask, 1500L)
        }

        private val fallbackCircleDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            val strokePx = (1.2f * binding.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            setStroke(strokePx, Color.parseColor("#55FFFFFF"))
        }

        fun bind(item: VideoItem) {
            previewBoundBvid = item.bvid
            stopHoverPreview(null)
            val focused = binding.root.hasFocus()
            binding.root.animate().cancel()
            binding.root.scaleX = if (focused) 1.045f else 1.0f
            binding.root.scaleY = if (focused) 1.045f else 1.0f
            binding.root.elevation = if (focused) 12f else 0f
            binding.thumbContainer.isActivated = focused

            binding.tvTitle.isSelected = false
            binding.tvTitle.isSingleLine = false
            val largeFont = com.bililitetv.BiliApp.authStorage.largeFontModeEnabled
            binding.tvTitle.textSize = if (largeFont) 15.5f else 13f
            binding.tvAuthor.textSize = if (largeFont) 13f else 11f
            resetTitlePresentation(largeFont)
            binding.tvTitle.text = item.title
            val authorName = item.author.ifBlank { "哔哩哔哩" }
            val dateText = if (item.pubDateSec > 0L) {
                " · " + (DATE_FMT.get()?.format(Date(item.pubDateSec * 1000L)) ?: "")
            } else ""
            binding.tvAuthor.text = "$authorName$dateText"
            binding.tvAvatarLetter.text = authorName.trim().firstOrNull()?.toString() ?: "B"
            val colorIdx = (authorName.hashCode() and 0x7fffffff) % FALLBACK_AVATAR_COLORS.size
            fallbackCircleDrawable.setColor(FALLBACK_AVATAR_COLORS[colorIdx])
            binding.tvAvatarLetter.background = fallbackCircleDrawable
            binding.tvAvatarLetter.visibility = View.VISIBLE

            binding.ivAvatar.setImageDrawable(null)
            if (item.avatarUrl.isNotBlank()) {
                binding.ivAvatar.visibility = View.VISIBLE
                binding.ivAvatar.load(ImageUrlOptimizer.forAvatar(item.avatarUrl)) {
                    size(120, 120)
                    allowRgb565(true)
                    crossfade(false)
                    memoryCachePolicy(CachePolicy.ENABLED)
                    diskCachePolicy(CachePolicy.ENABLED)
                    listener(
                        onSuccess = { _, _ -> binding.tvAvatarLetter.visibility = View.GONE },
                        onError = { _, _ -> binding.tvAvatarLetter.visibility = View.VISIBLE }
                    )
                }
            } else {
                binding.ivAvatar.visibility = View.GONE
            }

            if (item.recommendReason.isNotBlank()) {
                binding.tvRcmdReason.text = item.recommendReason
                binding.tvRcmdReason.visibility = View.VISIBLE
            } else {
                binding.tvRcmdReason.visibility = View.GONE
            }

            val durationText = formatDuration(item.durationSec)
            binding.tvDuration.text = durationText
            binding.tvDuration.visibility = if (durationText.isNotEmpty()) View.VISIBLE else View.GONE
            binding.tvViews.text = formatViews(item.viewCount)
            binding.tvViews.visibility = if (item.viewCount > 0L) View.VISIBLE else View.GONE

            bindWatchProgress(item)

            binding.ivCover.load(ImageUrlOptimizer.forCardCover(item.coverUrl)) {
                placeholder(com.bililitetv.R.drawable.skeleton_card_bg)
                error(com.bililitetv.R.drawable.skeleton_card_bg)
                fallback(com.bililitetv.R.drawable.skeleton_card_bg)
                size(COVER_WIDTH, COVER_HEIGHT)
                allowRgb565(true)
                memoryCachePolicy(CachePolicy.ENABLED)
                diskCachePolicy(CachePolicy.ENABLED)
                crossfade(false)
            }
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.045f else 1.0f
                // Static elevation avoids per-frame RenderThread dynamic shadow re-rasterization
                v.elevation = if (hasFocus) 12f else 0f
                v.animate().cancel()
                v.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .setDuration(if (hasFocus) 110L else 95L)
                    .setInterpolator(FOCUS_INTERPOLATOR)
                    .start()
                binding.thumbContainer.isActivated = hasFocus
                val useLargeFont = com.bililitetv.BiliApp.authStorage.largeFontModeEnabled
                resetTitlePresentation(useLargeFont)
                if (hasFocus) {
                    val r = Runnable {
                        val lay = binding.tvTitle.layout
                        val truncated = lay != null && lay.lineCount >= 2 && lay.getEllipsisCount(lay.lineCount - 1) > 0
                        if (!binding.root.hasFocus() || !truncated) return@Runnable
                        val density = binding.root.resources.displayMetrics.density
                        binding.tvTitle.isVerticalFadingEdgeEnabled = true
                        binding.tvTitle.setFadingEdgeLength((8 * density).toInt())
                        binding.tvTitle.ellipsize = null
                        binding.tvTitle.maxLines = 6
                        binding.tvTitle.post {
                            if (!binding.root.hasFocus()) return@post
                            val fullLay = binding.tvTitle.layout ?: return@post
                            val visibleH = (binding.tvTitle.height - binding.tvTitle.paddingTop - binding.tvTitle.paddingBottom).coerceAtLeast(1)
                            val maxScroll = (fullLay.height - visibleH).coerceAtLeast(0)
                            if (maxScroll <= 2) return@post
                            val scrollMs = (maxScroll * 36L).coerceIn(900L, 2600L)
                            val down = android.animation.ObjectAnimator.ofInt(binding.tvTitle, "scrollY", 0, maxScroll).apply {
                                duration = scrollMs
                                interpolator = android.view.animation.LinearInterpolator()
                            }
                            val up = android.animation.ObjectAnimator.ofInt(binding.tvTitle, "scrollY", maxScroll, 0).apply {
                                startDelay = 1200L
                                duration = 420L
                                interpolator = android.view.animation.DecelerateInterpolator()
                            }
                            titleScrollAnimator = android.animation.AnimatorSet().apply {
                                playSequentially(down, up)
                                start()
                            }
                        }
                    }
                    titleExpandRunnable = r
                    binding.root.postDelayed(r, 650L)
                }
                if (hasFocus) {
                    onItemFocused(item)
                    startHoverPreview(item)
                } else {
                    stopHoverPreview(item.coverUrl)
                }
            }
        }

        fun bindWatchProgress(item: VideoItem) {
            val snap = com.bililitetv.util.WatchProgressStore.get(item.bvid)
            val progSec = snap?.progressSec ?: item.progressSec
            val durSec = if (item.durationSec > 0) item.durationSec else (snap?.durationSec ?: 0)
            val isFinished = snap?.isFinished == true ||
                progSec == -1 ||
                (progSec > 0 && durSec > 15 && progSec >= durSec - 10)
            if (isFinished) {
                binding.pbProgress.progress = 100
                binding.pbProgress.visibility = View.VISIBLE
                binding.tvWatchedBadge.visibility = View.VISIBLE
                binding.ivCover.alpha = 0.70f
            } else if (progSec > 0 && durSec > 0) {
                val pct = ((progSec * 100L) / durSec).toInt().coerceIn(2, 100)
                binding.pbProgress.progress = pct
                binding.pbProgress.visibility = View.VISIBLE
                binding.tvWatchedBadge.visibility = View.GONE
                binding.ivCover.alpha = 1.0f
            } else {
                binding.pbProgress.visibility = View.GONE
                binding.tvWatchedBadge.visibility = View.GONE
                binding.ivCover.alpha = 1.0f
            }
        }
    }

    private fun formatDuration(sec: Int): String {
        if (sec <= 0) return ""
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun formatViews(views: Long): String = when {
        views >= 100_000_000L -> "▶ %.1f亿".format(views / 100_000_000.0)
        views >= 10_000L -> "▶ %.1f万".format(views / 10_000.0)
        views > 0L -> "▶ $views"
        else -> ""
    }
}
