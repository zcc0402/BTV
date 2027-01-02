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

class VideoCardAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onLongClick: (VideoItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {},
    private val onItemFocused: (VideoItem) -> Unit = {},
    private val onRequestHoverPreview: ((VideoItem, (List<Bitmap>) -> Unit) -> Unit)? = null,
    private val onItemFocusedAt: ((VideoItem, Int) -> Unit)? = null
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
        private val REUSABLE_CAL = object : ThreadLocal<java.util.Calendar>() {
            override fun initialValue(): java.util.Calendar = java.util.Calendar.getInstance()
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

        internal fun formatDurationFast(sec: Int): String {
            if (sec <= 0) return ""
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            val sb = StringBuilder(8)
            if (h > 0) {
                sb.append(h).append(':')
            }
            if (m < 10) sb.append('0')
            sb.append(m).append(':')
            if (s < 10) sb.append('0')
            sb.append(s)
            return sb.toString()
        }

        internal fun formatViewsFast(views: Long): String = when {
            views >= 100_000_000L -> {
                val tenths = (views + 5_000_000L) / 10_000_000L
                "▶ ${tenths / 10}.${tenths % 10}亿"
            }
            views >= 10_000L -> {
                val tenths = (views + 500L) / 1_000L
                "▶ ${tenths / 10}.${tenths % 10}万"
            }
            views > 0L -> "▶ $views"
            else -> ""
        }

        internal fun shouldTriggerNearEnd(
            position: Int,
            totalCount: Int,
            lastNotifiedCount: Int,
            threshold: Int = 6
        ): Boolean = totalCount > 0 && position >= totalCount - threshold && totalCount != lastNotifiedCount

        internal fun formatAuthorWithDate(
            authorName: String,
            pubDateSec: Long,
            timeZone: java.util.TimeZone? = null
        ): String {
            if (pubDateSec <= 0L) return authorName
            val cal = if (timeZone != null) {
                java.util.Calendar.getInstance(timeZone)
            } else {
                REUSABLE_CAL.get() ?: java.util.Calendar.getInstance()
            }
            cal.timeInMillis = pubDateSec * 1000L
            val y = cal.get(java.util.Calendar.YEAR)
            val m = cal.get(java.util.Calendar.MONTH) + 1
            val d = cal.get(java.util.Calendar.DAY_OF_MONTH)
            val sb = StringBuilder(authorName.length + 13)
            sb.append(authorName).append(" · ").append(y).append('-')
            if (m < 10) sb.append('0')
            sb.append(m).append('-')
            if (d < 10) sb.append('0')
            sb.append(d)
            return sb.toString()
        }

        internal fun firstAvatarLetter(authorName: String): String {
            for (i in 0 until authorName.length) {
                val ch = authorName[i]
                if (!ch.isWhitespace()) return ch.toString()
            }
            return "B"
        }
    }

    private val items = mutableListOf<VideoItem>()
    private var thumbOutlineProvider: ViewOutlineProvider? = null
    private var lastNearEndNotifiedSize: Int = -1
    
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
            lastNearEndNotifiedSize = -1
            notifyDataSetChanged()
            return
        }
        val oldIds = items.mapTo(HashSet(items.size)) { it.bvid }
        val overlap = newItems.count { it.bvid in oldIds }
        if (overlap == 0) {
            items.clear()
            items.addAll(newItems)
            lastNearEndNotifiedSize = -1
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
        lastNearEndNotifiedSize = -1
        diff.dispatchUpdatesTo(this)
    }

    fun appendItems(moreItems: List<VideoItem>) {
        if (moreItems.isEmpty()) return
        val existingBvids = items.mapTo(HashSet()) { it.bvid }
        val filtered = moreItems.filter { existingBvids.add(it.bvid) }
        if (filtered.isEmpty()) return
        val start = items.size
        items.addAll(filtered)
        lastNearEndNotifiedSize = -1
        notifyItemRangeInserted(start, filtered.size)
    }

    fun removeByBvid(bvid: String) {
        val idx = items.indexOfFirst { it.bvid == bvid }
        if (idx >= 0) {
            items.removeAt(idx)
            lastNearEndNotifiedSize = -1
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
        val provider = thumbOutlineProvider ?: run {
            val radiusPx = 14f * parent.resources.displayMetrics.density
        object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }.also { thumbOutlineProvider = it }
        }
        binding.thumbContainer.outlineProvider = provider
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
        if (shouldTriggerNearEnd(position, items.size, lastNearEndNotifiedSize)) {
            lastNearEndNotifiedSize = items.size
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

    override fun onViewDetachedFromWindow(holder: VideoViewHolder) {
        holder.resetFocusAnimationState()
        holder.stopHoverPreview(null)
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: VideoViewHolder) {
        holder.resetFocusAnimationState()
        holder.stopHoverPreview(null)
        holder.clearBoundMediaCache()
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
        private var lastLargeFont: Boolean? = null
        private var boundCoverUrl = ""
        private var boundAvatarUrl = ""
        private var boundItem: VideoItem? = null
        private var boundFallbackColor: Int = 0
        private val fallbackCircleDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            val strokePx = (1.2f * binding.root.resources.displayMetrics.density).toInt().coerceAtLeast(1)
            setStroke(strokePx, Color.parseColor("#55FFFFFF"))
        }

        init {
            binding.tvAvatarLetter.background = fallbackCircleDrawable
            binding.root.setOnClickListener {
                boundItem?.let(onClick)
            }
            binding.root.setOnLongClickListener {
                boundItem?.let(onLongClick)
                true
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.045f else 1.0f
                v.elevation = if (hasFocus) 12f else 0f
                v.animate().cancel()
                v.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .setDuration(if (hasFocus) 110L else 95L)
                    .setInterpolator(FOCUS_INTERPOLATOR)
                    .start()
                binding.thumbContainer.isActivated = hasFocus
                val item = boundItem ?: return@setOnFocusChangeListener
                if (hasFocus) {
                    onItemFocused(item)
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        onItemFocusedAt?.invoke(item, pos)
                    }
                    startHoverPreview(item)
                } else {
                    stopHoverPreview(item.coverUrl)
                }
            }
        }

        fun resetFocusAnimationState() {
            binding.root.animate().cancel()
            binding.root.scaleX = 1.0f
            binding.root.scaleY = 1.0f
            binding.root.elevation = 0f
            binding.thumbContainer.isActivated = false
        }

        fun clearBoundMediaCache() {
            boundCoverUrl = ""
            boundAvatarUrl = ""
            boundItem = null
        }

        private fun applyTypographyIfNeeded(largeFont: Boolean) {
            if (lastLargeFont == largeFont) return
            lastLargeFont = largeFont
            binding.tvTitle.isSelected = false
            binding.tvTitle.isSingleLine = false
            binding.tvTitle.maxLines = 2
            binding.tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
            binding.tvTitle.textSize = if (largeFont) 15.5f else 13f
            binding.tvAuthor.textSize = if (largeFont) 13f else 11f
            val fixedH = ((if (largeFont) 46 else 38) * binding.root.resources.displayMetrics.density).toInt()
            if (binding.tvTitle.layoutParams.height != fixedH) {
                binding.tvTitle.layoutParams = binding.tvTitle.layoutParams.apply { height = fixedH }
            }
        }
        private var hoverStartRunnable: Runnable? = null
        private var frameCycleRunnable: Runnable? = null

        fun stopHoverPreview(restoreCoverUrl: String?) {
            if (!previewActive && hoverStartRunnable == null && frameCycleRunnable == null) return
            hoverStartRunnable?.let { binding.root.removeCallbacks(it) }
            frameCycleRunnable?.let { binding.root.removeCallbacks(it) }
            hoverStartRunnable = null
            frameCycleRunnable = null
            val wasActive = previewActive
            previewActive = false
            previewFrames = emptyList()
            previewFrameIdx = 0
            binding.tvPreviewBadge.visibility = View.GONE
            if (wasActive) boundCoverUrl = ""
            if (wasActive && !restoreCoverUrl.isNullOrBlank() && binding.root.isAttachedToWindow) {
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
            stopHoverPreview(null)
            val targetBvid = item.bvid
            val startTask = Runnable {
                if (!binding.root.isAttachedToWindow || !binding.root.hasFocus() || previewBoundBvid != targetBvid) return@Runnable
                provider(item) { frames ->
                    if (!binding.root.isAttachedToWindow || !binding.root.hasFocus() || previewBoundBvid != targetBvid || frames.isEmpty()) return@provider
                    previewFrames = frames
                    previewFrameIdx = 0
                    previewActive = true
                    binding.tvPreviewBadge.visibility = View.VISIBLE
                    val cycle = object : Runnable {
                        override fun run() {
                            if (!binding.root.isAttachedToWindow || !binding.root.hasFocus() || previewBoundBvid != targetBvid || previewFrames.isEmpty()) return
                            val frame = previewFrames[previewFrameIdx % previewFrames.size]
                            if (frame.isRecycled) {
                                stopHoverPreview(item.coverUrl)
                                return
                            }
                            binding.ivCover.setImageBitmap(frame)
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

        fun bind(item: VideoItem) {
            boundItem = item
            previewBoundBvid = item.bvid
            stopHoverPreview(null)
            val focused = binding.root.hasFocus()
            binding.root.animate().cancel()
            binding.root.scaleX = if (focused) 1.045f else 1.0f
            binding.root.scaleY = if (focused) 1.045f else 1.0f
            binding.root.elevation = if (focused) 12f else 0f
            binding.thumbContainer.isActivated = focused

            val largeFont = com.bililitetv.BiliApp.authStorage.largeFontModeEnabled
            applyTypographyIfNeeded(largeFont)
            binding.tvTitle.text = item.title
            val authorName = item.author.ifBlank { "哔哩哔哩" }
            binding.tvAuthor.text = formatAuthorWithDate(authorName, item.pubDateSec)
            binding.tvAvatarLetter.text = firstAvatarLetter(authorName)
            val colorIdx = (authorName.hashCode() and 0x7fffffff) % FALLBACK_AVATAR_COLORS.size
            val nextColor = FALLBACK_AVATAR_COLORS[colorIdx]
            if (boundFallbackColor != nextColor) {
                boundFallbackColor = nextColor
                fallbackCircleDrawable.setColor(nextColor)
            }
            binding.tvAvatarLetter.visibility = View.VISIBLE

            val targetAvatar = if (item.avatarUrl.isNotBlank()) ImageUrlOptimizer.forAvatar(item.avatarUrl) else ""
            if (targetAvatar != boundAvatarUrl) {
                boundAvatarUrl = targetAvatar
                binding.ivAvatar.dispose()
                binding.ivAvatar.setImageDrawable(null)
                if (targetAvatar.isNotBlank()) {
                    binding.ivAvatar.visibility = View.VISIBLE
                    binding.ivAvatar.load(targetAvatar) {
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
            } else if (targetAvatar.isNotBlank() && binding.ivAvatar.drawable != null) {
                binding.tvAvatarLetter.visibility = View.GONE
            }

            if (item.recommendReason.isNotBlank()) {
                binding.tvRcmdReason.text = item.recommendReason
                binding.tvRcmdReason.visibility = View.VISIBLE
            } else {
                binding.tvRcmdReason.visibility = View.GONE
            }

            val durationText = formatDurationFast(item.durationSec)
            binding.tvDuration.text = durationText
            binding.tvDuration.visibility = if (durationText.isNotEmpty()) View.VISIBLE else View.GONE
            binding.tvViews.text = formatViewsFast(item.viewCount)
            binding.tvViews.visibility = if (item.viewCount > 0L) View.VISIBLE else View.GONE

            bindWatchProgress(item)

            val targetCover = ImageUrlOptimizer.forCardCover(item.coverUrl)
            if (targetCover != boundCoverUrl || binding.ivCover.drawable == null) {
                boundCoverUrl = targetCover
                binding.ivCover.load(targetCover) {
                    placeholder(com.bililitetv.R.drawable.skeleton_card_bg)
                    error(com.bililitetv.R.drawable.skeleton_card_bg)
                    fallback(com.bililitetv.R.drawable.skeleton_card_bg)
                    size(COVER_WIDTH, COVER_HEIGHT)
                    allowRgb565(true)
                    memoryCachePolicy(CachePolicy.ENABLED)
                    diskCachePolicy(CachePolicy.ENABLED)
                    crossfade(false)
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
}
