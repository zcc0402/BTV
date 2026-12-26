package com.bililitetv.ui

import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.request.CachePolicy
import com.bililitetv.R
import com.bililitetv.databinding.ItemPlayerRelatedBinding
import com.bililitetv.model.VideoItem
import com.bililitetv.util.ImageUrlOptimizer

class MiniRelatedAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onNearEnd: (() -> Unit)? = null
) : RecyclerView.Adapter<MiniRelatedAdapter.MiniHolder>() {

    companion object {
        private const val COVER_WIDTH = 480
        private const val COVER_HEIGHT = 270
        private val FOCUS_INTERPOLATOR = DecelerateInterpolator(1.5f)
    }

    private val items = mutableListOf<VideoItem>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        val it = items.getOrNull(position) ?: return position.toLong()
        return "${it.bvid}:${it.cid}".hashCode().toLong()
    }

    fun submit(list: List<VideoItem>) {
        val oldList = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition].bvid == list[newItemPosition].bvid &&
                    oldList[oldItemPosition].cid == list[newItemPosition].cid
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition] == list[newItemPosition]
        })
        items.clear()
        items.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    fun append(more: List<VideoItem>) {
        if (more.isEmpty()) return
        val existing = items.mapTo(HashSet(items.size)) { "${it.bvid}:${it.cid}" }
        val filtered = more.filter { existing.add("${it.bvid}:${it.cid}") }
        if (filtered.isEmpty()) return
        val start = items.size
        items.addAll(filtered)
        notifyItemRangeInserted(start, filtered.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MiniHolder {
        val binding = ItemPlayerRelatedBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        val radiusPx = 10f * parent.resources.displayMetrics.density
        binding.thumbContainer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.thumbContainer.clipToOutline = true
        return MiniHolder(binding)
    }

    override fun onBindViewHolder(holder: MiniHolder, position: Int) {
        holder.bind(items[position])
        if (items.size >= 4 && position >= items.size - 4) {
            holder.itemView.post { onNearEnd?.invoke() }
        }
    }

    override fun onViewRecycled(holder: MiniHolder) {
        holder.onRecycled()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    inner class MiniHolder(
        private val binding: ItemPlayerRelatedBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun onRecycled() {
            binding.root.animate().cancel()
            binding.ivMiniCover.dispose()
        }

        fun bind(item: VideoItem) {
            val focused = binding.root.hasFocus()
            binding.root.animate().cancel()
            binding.root.scaleX = if (focused) 1.04f else 1.0f
            binding.root.scaleY = if (focused) 1.04f else 1.0f
            binding.thumbContainer.isActivated = focused

            binding.tvMiniTitle.text = item.title
            binding.tvMiniSub.text = item.author.ifBlank { "哔哩哔哩" }

            val viewsText = formatViews(item.viewCount)
            binding.tvMiniViews.text = viewsText
            binding.tvMiniViews.visibility = if (viewsText.isNotEmpty()) View.VISIBLE else View.GONE

            val badge = if (item.durationSec > 0) formatDuration(item.durationSec) else ""
            binding.tvMiniBadge.text = badge
            binding.tvMiniBadge.visibility = if (badge.isNotEmpty()) View.VISIBLE else View.GONE

            if (item.coverUrl.isNotBlank()) {
                binding.ivMiniCover.load(ImageUrlOptimizer.forCardCover(item.coverUrl)) {
                    placeholder(R.drawable.skeleton_card_bg)
                    error(R.drawable.skeleton_card_bg)
                    fallback(R.drawable.skeleton_card_bg)
                    size(COVER_WIDTH, COVER_HEIGHT)
                    allowRgb565(true)
                    memoryCachePolicy(CachePolicy.ENABLED)
                    diskCachePolicy(CachePolicy.ENABLED)
                    crossfade(false)
                }
            } else {
                binding.ivMiniCover.dispose()
                binding.ivMiniCover.setImageResource(R.drawable.skeleton_card_bg)
            }

            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                binding.thumbContainer.isActivated = hasFocus
                v.animate().cancel()
                val s = if (hasFocus) 1.04f else 1.0f
                v.animate()
                    .scaleX(s)
                    .scaleY(s)
                    .setDuration(if (hasFocus) 110L else 90L)
                    .setInterpolator(FOCUS_INTERPOLATOR)
                    .start()
            }
        }
    }

    private fun formatDuration(sec: Int): String {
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
