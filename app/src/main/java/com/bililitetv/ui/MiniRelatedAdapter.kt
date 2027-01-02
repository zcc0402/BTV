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
    private val onNearEnd: (() -> Unit)? = null,
    private val onItemFocusedAt: ((VideoItem, Int) -> Unit)? = null
) : RecyclerView.Adapter<MiniRelatedAdapter.MiniHolder>() {

    companion object {
        const val MINI_COVER_WIDTH = 320
        const val MINI_COVER_HEIGHT = 180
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
        
        internal fun isDisjointSwap(oldKeys: List<String>, newKeys: List<String>): Boolean {
            if (oldKeys.isEmpty() || newKeys.isEmpty()) return true
            val oldSet = oldKeys.toHashSet()
            return newKeys.none { it in oldSet }
        }
    }

    private val items = mutableListOf<VideoItem>()

    init {
        setHasStableIds(true)
    }

    fun currentItems(): List<VideoItem> = items.toList()

    override fun getItemId(position: Int): Long {
        val it = items.getOrNull(position) ?: return position.toLong()
        return "${it.bvid}:${it.cid}".hashCode().toLong()
    }

    fun submit(list: List<VideoItem>) {
       if (items.isEmpty() || list.isEmpty()) {
           items.clear()
           items.addAll(list)
           notifyDataSetChanged()
           return
       }
        val oldList = items.toList()
        val oldKeys = oldList.map { "${it.bvid}:${it.cid}" }
        val newKeys = list.map { "${it.bvid}:${it.cid}" }
        if (isDisjointSwap(oldKeys, newKeys)) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
            return
        }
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

        private var boundItem: VideoItem? = null
        private var boundCoverUrl: String = ""

        init {
            binding.root.setOnClickListener {
                boundItem?.let(onClick)
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                v.animate().cancel()
                val s = if (hasFocus) 1.04f else 1.0f
                v.animate().scaleX(s).scaleY(s).setDuration(100L).start()
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    val item = boundItem
                    if (pos != RecyclerView.NO_POSITION && item != null) {
                        onItemFocusedAt?.invoke(item, pos)
                    }
                }
            }
        }

        fun bind(item: VideoItem) {
            boundItem = item
            binding.tvMiniTitle.text = item.title
            binding.tvMiniSub.text = item.author.ifBlank { "哔哩哔哩" }
           val badge = formatDurationFast(item.durationSec)
            binding.tvMiniBadge.text = badge
            binding.tvMiniBadge.visibility = if (badge.isNotEmpty()) View.VISIBLE else View.GONE
            val coverUrl = if (item.coverUrl.isNotBlank()) ImageUrlOptimizer.forMiniCover(item.coverUrl) else ""
            if (coverUrl != boundCoverUrl) {
                boundCoverUrl = coverUrl
                if (coverUrl.isNotBlank()) {
                    binding.ivMiniCover.load(coverUrl) {
                        size(MINI_COVER_WIDTH, MINI_COVER_HEIGHT)
                        crossfade(false)
                        allowRgb565(true)
                    }
                } else {
                    binding.ivMiniCover.dispose()
                    binding.ivMiniCover.setImageDrawable(null)
                }
            }
            binding.root.animate().cancel()
            val initScale = if (binding.root.hasFocus()) 1.04f else 1.0f
            binding.root.scaleX = initScale
            binding.root.scaleY = initScale
        }
    }

}
