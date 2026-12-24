package com.bililitetv.ui

import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation
import com.bililitetv.databinding.ItemVideoCardBinding
import com.bililitetv.model.VideoItem

class VideoCardAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onLongClick: (VideoItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {},
    private val onItemFocused: (VideoItem) -> Unit = {}
) : RecyclerView.Adapter<VideoCardAdapter.VideoViewHolder>() {

    private val items = mutableListOf<VideoItem>()

    fun currentItems(): List<VideoItem> = items.toList()

    fun submitNewList(newItems: List<VideoItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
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
        val changed = items.removeAll { it.upMid == upMid }
        if (changed) notifyDataSetChanged()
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

    override fun getItemCount(): Int = items.size

    inner class VideoViewHolder(
        private val binding: ItemVideoCardBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VideoItem) {
            val focused = binding.root.hasFocus()
            binding.root.animate().cancel()
            binding.root.scaleX = if (focused) 1.055f else 1.0f
            binding.root.scaleY = if (focused) 1.055f else 1.0f
            binding.root.elevation = if (focused) 18f else 0f
            binding.thumbContainer.isActivated = focused

            binding.tvTitle.text = item.title
            binding.tvAuthor.text = item.author.ifBlank { "哔哩哔哩" }
            binding.tvAvatarLetter.text = item.author.trim().firstOrNull()?.toString() ?: "B"
            if (item.avatarUrl.isNotBlank()) {
                binding.ivAvatar.visibility = View.VISIBLE
                binding.ivAvatar.load(item.avatarUrl) {
                    crossfade(true)
                    transformations(CircleCropTransformation())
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

            if (item.progressSec > 0 && item.durationSec > 0) {
                val pct = ((item.progressSec * 100L) / item.durationSec).toInt().coerceIn(1, 100)
                binding.pbProgress.progress = pct
                binding.pbProgress.visibility = View.VISIBLE
            } else {
                binding.pbProgress.visibility = View.GONE
            }

            binding.ivCover.load(item.coverUrl) { crossfade(true) }
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnLongClickListener {
                onLongClick(item)
                true
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.055f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
                v.elevation = if (hasFocus) 18f else 0f
                binding.thumbContainer.isActivated = hasFocus
                if (hasFocus) onItemFocused(item)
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
