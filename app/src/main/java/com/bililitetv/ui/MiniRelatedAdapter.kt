package com.bililitetv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.bililitetv.databinding.ItemPlayerRelatedBinding
import com.bililitetv.model.VideoItem

/**
 * Compact horizontal card adapter for PlayerActivity bottom Related / Episodes shelf.
 */
class MiniRelatedAdapter(
    private val onClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<MiniRelatedAdapter.MiniHolder>() {

    private val items = mutableListOf<VideoItem>()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items.getOrNull(position)?.bvid?.hashCode()?.toLong() ?: position.toLong()

    fun submit(list: List<VideoItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MiniHolder {
        val binding = ItemPlayerRelatedBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return MiniHolder(binding)
    }

    override fun onBindViewHolder(holder: MiniHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class MiniHolder(
        private val binding: ItemPlayerRelatedBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VideoItem) {
            binding.tvMiniTitle.text = item.title
            binding.tvMiniSub.text = item.author.ifBlank { "哔哩哔哩" }
            val badge = if (item.durationSec > 0) formatDuration(item.durationSec) else ""
            binding.tvMiniBadge.text = badge
            binding.tvMiniBadge.visibility = if (badge.isNotEmpty()) View.VISIBLE else View.GONE
            if (item.coverUrl.isNotBlank()) {
                binding.ivMiniCover.load(item.coverUrl) { crossfade(true) }
            } else {
                binding.ivMiniCover.setImageDrawable(null)
            }
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                val s = if (hasFocus) 1.05f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(110).start()
            }
        }
    }

    private fun formatDuration(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return "%02d:%02d".format(m, s)
    }
}
