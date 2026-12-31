package com.bililitetv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.bililitetv.databinding.ItemPlayerRelatedBinding
import com.bililitetv.model.VideoItem
import com.bililitetv.util.ImageUrlOptimizer

class MiniRelatedAdapter(
    private val onClick: (VideoItem) -> Unit,
    private val onNearEnd: (() -> Unit)? = null
) : RecyclerView.Adapter<MiniRelatedAdapter.MiniHolder>() {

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
        val start = items.size
        items.addAll(more)
        notifyItemRangeInserted(start, more.size)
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
        if (items.size >= 4 && position >= items.size - 8) {
            onNearEnd?.invoke()
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onViewDetachedFromWindow(holder: MiniHolder) {
        super.onViewDetachedFromWindow(holder)
        holder.itemView.animate().cancel()
    }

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
                binding.ivMiniCover.load(ImageUrlOptimizer.forMiniCover(item.coverUrl)) {
                    size(320, 180)
                    crossfade(false)
                    allowRgb565(true)
                }
            } else {
                binding.ivMiniCover.dispose()
                binding.ivMiniCover.setImageDrawable(null)
            }
            binding.root.animate().cancel()
            val initScale = if (binding.root.hasFocus()) 1.04f else 1.0f
            binding.root.scaleX = initScale
            binding.root.scaleY = initScale
            binding.root.setOnClickListener { onClick(item) }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                v.animate().cancel()
                val s = if (hasFocus) 1.04f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(100L).start()
            }
        }
    }

    private fun formatDuration(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
