package com.bililitetv.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.bililitetv.databinding.ItemCommentBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.util.TimeFormat

class CommentAdapter(
    private val onCommentClick: (CommentItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {}
) : RecyclerView.Adapter<CommentAdapter.CommentHolder>() {

    private val items = mutableListOf<CommentItem>()

    fun submit(list: List<CommentItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun append(more: List<CommentItem>) {
        if (more.isEmpty()) return
        val start = items.size
        items.addAll(more)
        notifyItemRangeInserted(start, more.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CommentHolder {
        val binding = ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return CommentHolder(binding)
    }

    override fun onBindViewHolder(holder: CommentHolder, position: Int) {
        val item = items[position]
        val topPrefix = if (item.isTop) "[置顶] " else ""
        val upBadge = if (item.upLiked) "  · ❤️ UP赞过" else ""
        holder.binding.tvCommentAuthor.text = "$topPrefix${item.author}$upBadge"
        holder.binding.tvCommentBody.text = item.content
        val timeText = TimeFormat.relativeTime(item.ctimeSec).let { if (it.isNotBlank()) " · $it" else "" }
        val replyTag = if (item.replyCount > 0) " · 💬${item.replyCount}" else ""
        holder.binding.tvCommentLikes.text = "👍 ${item.likes}$replyTag$timeText"

        if (item.images.isNotEmpty()) {
            val first = item.images.first()
            val isLong = first.width > 0 && first.height > first.width * 1.8
            holder.binding.layoutCommentImages.visibility = View.VISIBLE
            holder.binding.ivCommentThumb.load(first.url) { crossfade(true) }
            val typeTag = if (isLong) "长图" else "图片"
            holder.binding.tvCommentImageBadge.text = "🖼 ${item.images.size}张$typeTag · 点击查看大图"
        } else {
            holder.binding.layoutCommentImages.visibility = View.GONE
        }

        val previews = item.previewReplies
        if (previews.isNotEmpty() || item.replyCount > 0) {
            holder.binding.layoutPreviewReplies.visibility = View.VISIBLE
            val p1 = previews.getOrNull(0)
            if (p1 != null) {
                holder.binding.tvPreviewReply1.visibility = View.VISIBLE
                holder.binding.tvPreviewReply1.text = "${p1.author}：${p1.content}"
            } else {
                holder.binding.tvPreviewReply1.visibility = View.GONE
            }
            val p2 = previews.getOrNull(1)
            if (p2 != null) {
                holder.binding.tvPreviewReply2.visibility = View.VISIBLE
                holder.binding.tvPreviewReply2.text = "${p2.author}：${p2.content}"
            } else {
                holder.binding.tvPreviewReply2.visibility = View.GONE
            }
            val count = item.replyCount.coerceAtLeast(previews.size)
            holder.binding.tvPreviewMore.text = "💬 共 $count 条回复 · 按确认展开楼中楼 ›"
        } else {
            holder.binding.layoutPreviewReplies.visibility = View.GONE
        }

        holder.binding.root.setOnClickListener { onCommentClick(item) }
        if (position >= items.size - 4) {
            onNearEnd()
        }
    }

    override fun getItemCount(): Int = items.size

    class CommentHolder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
}
