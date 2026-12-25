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
import coil.load
import coil.transform.CircleCropTransformation
import com.bililitetv.databinding.ItemVideoCardBinding
import com.bililitetv.model.VideoItem
import com.bililitetv.util.ImageUrlOptimizer

class VideoCardAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onLongClick: (VideoItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {},
    private val onItemFocused: (VideoItem) -> Unit = {},
    private val onRequestHoverPreview: ((VideoItem, (List<Bitmap>) -> Unit) -> Unit)? = null
) : RecyclerView.Adapter<VideoCardAdapter.VideoViewHolder>() {

    companion object {
        // Harmonious low-saturation Morandi palette for rare endpoints without avatar URLs
        private val FOCUS_INTERPOLATOR = android.view.animation.OvershootInterpolator(1.12f)
        private val BLUR_INTERPOLATOR = android.view.animation.DecelerateInterpolator(1.5f)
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

    fun submitNewList(newItems: List<VideoItem>) {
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
        return VideoViewHolder(binding)
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(items[position])
        if (position >= items.size - 6) {
            onNearEnd()
        }
    }

    override fun onViewRecycled(holder: VideoViewHolder) {
        holder.stopHoverPreview(null)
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
        private var hoverStartRunnable: Runnable? = null
        private var frameCycleRunnable: Runnable? = null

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
                    size(480, 270)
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
            binding.root.scaleX = if (focused) 1.055f else 1.0f
            binding.root.scaleY = if (focused) 1.055f else 1.0f
            binding.root.elevation = if (focused) 18f else 0f
            binding.thumbContainer.isActivated = focused

            binding.tvTitle.isSelected = false
            binding.tvTitle.isSingleLine = false
            binding.tvTitle.maxLines = 2
            binding.tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
            binding.tvTitle.text = item.title
            val authorName = item.author.ifBlank { "哔哩哔哩" }
            binding.tvAuthor.text = authorName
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
                    crossfade(true)
                    transformations(CircleCropTransformation())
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

            val isFinished = item.progressSec == -1 ||
                (item.progressSec > 0 && item.durationSec > 15 && item.progressSec >= item.durationSec - 10)
            if (isFinished) {
                binding.pbProgress.progress = 100
                binding.pbProgress.visibility = View.VISIBLE
                binding.tvWatchedBadge.visibility = View.VISIBLE
            } else if (item.progressSec > 0 && item.durationSec > 0) {
                val pct = ((item.progressSec * 100L) / item.durationSec).toInt().coerceIn(2, 100)
                binding.pbProgress.progress = pct
                binding.pbProgress.visibility = View.VISIBLE
                binding.tvWatchedBadge.visibility = View.GONE
            } else {
                binding.pbProgress.visibility = View.GONE
                binding.tvWatchedBadge.visibility = View.GONE
            }

            binding.ivCover.load(ImageUrlOptimizer.forCardCover(item.coverUrl)) {
                placeholder(com.bililitetv.R.drawable.skeleton_card_bg)
                size(480, 270)
                crossfade(true)
            }
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.055f else 1.0f
                v.animate().cancel()
                v.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .translationZ(if (hasFocus) 18f else 0f)
                    .setDuration(if (hasFocus) 200L else 150L)
                    .setInterpolator(if (hasFocus) FOCUS_INTERPOLATOR else BLUR_INTERPOLATOR)
                    .start()
                binding.thumbContainer.isActivated = hasFocus
                if (hasFocus) {
                    onItemFocused(item)
                    startHoverPreview(item)
                } else {
                    stopHoverPreview(item.coverUrl)
                }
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
