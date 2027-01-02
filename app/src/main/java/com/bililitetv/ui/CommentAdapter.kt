package com.bililitetv.ui

import android.graphics.Color
import android.graphics.Outline
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.bililitetv.databinding.ItemCommentBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.util.CommentEmoteRenderer
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.TimeFormat

class CommentAdapter(
    private val onCommentClick: (CommentItem) -> Unit = {},
    private val onAvatarClick: (CommentItem) -> Unit = {},
    private val onImageClick: (CommentItem) -> Unit = {},
    private val onNearEnd: () -> Unit = {}
) : RecyclerView.Adapter<CommentAdapter.CommentHolder>() {

    companion object {
        private val AVATAR_FOCUS_INTERP = OvershootInterpolator(1.25f)
        private val AVATAR_BLUR_INTERP = DecelerateInterpolator()
        private val VIP_CYAN = Color.parseColor("#FF22D3EE")
        private val NORMAL_AUTHOR = Color.parseColor("#FFF5F5F7")
        private val MUTED_META = Color.parseColor("#FF9CA3AF")
        private val OVAL_OUTLINE_PROVIDER = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }

        internal fun formatCompactCount(count: Int): String {
            if (count < 10_000) return count.toString()
            val tenths = (count + 500) / 1000
            val whole = tenths / 10
            val frac = tenths % 10
            return if (frac == 0) "${whole}万" else "${whole}.${frac}万"
        }

        internal fun shouldTriggerNearEnd(
            position: Int,
            totalCount: Int,
            lastNotifiedCount: Int,
            threshold: Int = 4
        ): Boolean = totalCount > 0 && position >= totalCount - threshold && totalCount != lastNotifiedCount

        internal fun firstAuthorInitial(author: String): String {
            for (i in 0 until author.length) {
                val ch = author[i]
                if (!ch.isWhitespace()) return ch.uppercaseChar().toString()
            }
            return "U"
        }
    }

    private val items = mutableListOf<CommentItem>()
    private var lastNearEndNotifiedSize: Int = -1

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long =
        items.getOrNull(position)?.rpid?.takeIf { it != 0L } ?: position.toLong()

    fun currentItems(): List<CommentItem> = items.toList()

    fun submit(list: List<CommentItem>) {
        if (items.isEmpty() || list.isEmpty()) {
            items.clear()
            items.addAll(list)
            lastNearEndNotifiedSize = -1
            notifyDataSetChanged()
            return
        }
        val oldIds = items.mapTo(HashSet(items.size)) { it.rpid }
        if (list.none { it.rpid != 0L && it.rpid in oldIds }) {
            items.clear()
            items.addAll(list)
            lastNearEndNotifiedSize = -1
            notifyDataSetChanged()
            return
        }
        val oldList = items.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldList.size
            override fun getNewListSize(): Int = list.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition].rpid == list[newItemPosition].rpid
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldList[oldItemPosition] == list[newItemPosition]
        })
        items.clear()
        items.addAll(list)
        lastNearEndNotifiedSize = -1
        diff.dispatchUpdatesTo(this)
    }

    fun append(more: List<CommentItem>) {
        if (more.isEmpty()) return
        val existing = items.mapTo(HashSet()) { it.rpid }
        val unique = more.filter { it.rpid == 0L || existing.add(it.rpid) }
        if (unique.isEmpty()) return
        val start = items.size
        items.addAll(unique)
        lastNearEndNotifiedSize = -1
        notifyItemRangeInserted(start, unique.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CommentHolder {
        val binding = ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val holder = CommentHolder(binding)
        binding.ivCommentAvatar.outlineProvider = OVAL_OUTLINE_PROVIDER
        binding.ivCommentAvatar.clipToOutline = true
        binding.layoutCommentAvatar.setOnFocusChangeListener { v, hasFocus ->
            v.animate().cancel()
            v.animate()
                .scaleX(if (hasFocus) 1.16f else 1f)
                .scaleY(if (hasFocus) 1.16f else 1f)
                .setDuration(if (hasFocus) 110L else 90L)
                .setInterpolator(if (hasFocus) AVATAR_FOCUS_INTERP else AVATAR_BLUR_INTERP)
                .start()
        }
        binding.layoutCommentAvatar.setOnClickListener { holder.boundItem?.let(onAvatarClick) }
        binding.layoutCommentImages.setOnClickListener { holder.boundItem?.let { if (it.images.isNotEmpty()) onImageClick(it) } }
        binding.root.setOnClickListener { holder.boundItem?.let(onCommentClick) }
        return holder
    }

    override fun onBindViewHolder(holder: CommentHolder, position: Int) {
        val item = items[position]
        holder.boundItem = item
        val initial = firstAuthorInitial(item.author)
        holder.binding.tvCommentAvatarInitial.text = initial
        val avatarUrl = if (item.avatar.isNotBlank()) ImageUrlOptimizer.forAvatar(item.avatar) else ""
        if (avatarUrl != holder.boundAvatarUrl) {
            holder.boundAvatarUrl = avatarUrl
            if (avatarUrl.isNotBlank()) {
                holder.binding.ivCommentAvatar.visibility = View.VISIBLE
                holder.binding.ivCommentAvatar.load(avatarUrl) {
                    size(120, 120)
                    crossfade(false)
                    allowRgb565(true)
                }
            } else {
                holder.binding.ivCommentAvatar.dispose()
                holder.binding.ivCommentAvatar.setImageDrawable(null)
                holder.binding.ivCommentAvatar.visibility = View.GONE
            }
        } else {
            holder.binding.ivCommentAvatar.visibility = if (avatarUrl.isNotBlank()) View.VISIBLE else View.GONE
        }

        val avatarFocused = holder.binding.layoutCommentAvatar.hasFocus()
        holder.binding.layoutCommentAvatar.animate().cancel()
        holder.binding.layoutCommentAvatar.scaleX = if (avatarFocused) 1.16f else 1f
        holder.binding.layoutCommentAvatar.scaleY = if (avatarFocused) 1.16f else 1f

        val topPrefix = if (item.isTop) "[置顶] " else ""
        val lvTag = if (item.level > 0) "  LV${item.level}" else ""
        val upBadge = if (item.upLiked) "  · UP赞过" else ""
        holder.binding.tvCommentAuthor.text = "$topPrefix${item.author}$lvTag$upBadge"
        holder.binding.tvCommentAuthor.setTextColor(if (item.isVip) VIP_CYAN else NORMAL_AUTHOR)

        if (item.isVip) {
            holder.binding.tvCommentVipBadge.visibility = View.VISIBLE
            holder.binding.tvCommentVipBadge.text = item.vipLabel.ifBlank { "大会员" }
        } else {
            holder.binding.tvCommentVipBadge.visibility = View.GONE
        }

        CommentEmoteRenderer.bind(holder.binding.tvCommentBody, item.content, item.emotes, item.rpid)

        if (item.links.isNotEmpty()) {
            holder.binding.tvCommentLinks.visibility = View.VISIBLE
            holder.binding.tvCommentLinks.text = item.links.joinToString("  ·  ") { it.label }
        } else {
            holder.binding.tvCommentLinks.visibility = View.GONE
        }

        // Single compact footer: Time · IP on left, Like icon + count on right
        val relTime = TimeFormat.relativeTime(item.ctimeSec)
        val hasTime = relTime.isNotBlank()
        val hasIp = item.ipLocation.isNotBlank()
        val metaText = when {
            hasTime && hasIp -> "$relTime · ${item.ipLocation}"
            hasTime -> relTime
            hasIp -> item.ipLocation
            else -> ""
        }
        holder.binding.tvCommentLikes.text = metaText
        val hasLikes = item.likes > 0
        if (hasLikes) {
            holder.binding.ivCommentLikeIcon.visibility = View.VISIBLE
            holder.binding.tvCommentLikeCount.visibility = View.VISIBLE
            holder.binding.tvCommentLikeCount.text = formatCompactCount(item.likes)
            val likeColor = if (item.upLiked) VIP_CYAN else MUTED_META
            holder.binding.tvCommentLikeCount.setTextColor(likeColor)
            holder.binding.ivCommentLikeIcon.setColorFilter(likeColor)
        } else {
            holder.binding.ivCommentLikeIcon.visibility = View.GONE
            holder.binding.tvCommentLikeCount.visibility = View.GONE
        }
        holder.binding.layoutCommentMetaRow.visibility =
            if (metaText.isEmpty() && !hasLikes) View.GONE else View.VISIBLE

        if (item.images.isNotEmpty()) {
            val first = item.images.first()
            val isLong = first.width > 0 && first.height > first.width * 3.5
            val thumbUrl = ImageUrlOptimizer.forCommentThumb(first.url)
            holder.binding.layoutCommentImages.visibility = View.VISIBLE
            if (thumbUrl != holder.boundThumbUrl) {
                holder.boundThumbUrl = thumbUrl
                holder.binding.ivCommentThumb.load(thumbUrl) {
                    size(360, 360)
                    crossfade(false)
                    allowRgb565(true)
                }
            }
            val badgeText = when {
                item.images.size > 1 -> "${item.images.size}图"
                isLong -> "长图"
                else -> ""
            }
            if (badgeText.isNotEmpty()) {
                holder.binding.tvCommentImageBadge.visibility = View.VISIBLE
                holder.binding.tvCommentImageBadge.text = badgeText
            } else {
                holder.binding.tvCommentImageBadge.visibility = View.GONE
            }
        } else {
            if (holder.boundThumbUrl.isNotEmpty()) {
                holder.boundThumbUrl = ""
                holder.binding.ivCommentThumb.dispose()
                holder.binding.ivCommentThumb.setImageDrawable(null)
            }
            holder.binding.layoutCommentImages.visibility = View.GONE
        }

        val previews = item.previewReplies
        if (previews.isNotEmpty() || item.replyCount > 0) {
            holder.binding.layoutPreviewReplies.visibility = View.VISIBLE
            val p1 = previews.getOrNull(0)
            if (p1 != null) {
                holder.binding.tvPreviewReply1.visibility = View.VISIBLE
                CommentEmoteRenderer.bind(
                    holder.binding.tvPreviewReply1,
                    "${p1.author}：${p1.content}",
                    p1.emotes,
                    p1.rpid
                )
            } else {
                holder.binding.tvPreviewReply1.visibility = View.GONE
            }
            val p2 = previews.getOrNull(1)
            if (p2 != null) {
                holder.binding.tvPreviewReply2.visibility = View.VISIBLE
                CommentEmoteRenderer.bind(
                    holder.binding.tvPreviewReply2,
                    "${p2.author}：${p2.content}",
                    p2.emotes,
                    p2.rpid
                )
            } else {
                holder.binding.tvPreviewReply2.visibility = View.GONE
            }
            val count = item.replyCount.coerceAtLeast(previews.size)
            holder.binding.tvPreviewMore.text = "共 $count 条回复 ›"
        } else {
            holder.binding.layoutPreviewReplies.visibility = View.GONE
        }

       if (shouldTriggerNearEnd(position, items.size, lastNearEndNotifiedSize)) {
            lastNearEndNotifiedSize = items.size
            onNearEnd()
       }
    }

    override fun onViewDetachedFromWindow(holder: CommentHolder) {
        holder.binding.layoutCommentAvatar.animate().cancel()
        holder.binding.layoutCommentAvatar.scaleX = 1f
        holder.binding.layoutCommentAvatar.scaleY = 1f
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: CommentHolder) {
        holder.binding.layoutCommentAvatar.animate().cancel()
        holder.binding.layoutCommentAvatar.scaleX = 1f
        holder.binding.layoutCommentAvatar.scaleY = 1f
        holder.boundItem = null
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    class CommentHolder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root) {
        var boundItem: CommentItem? = null
        var boundAvatarUrl: String = ""
        var boundThumbUrl: String = ""
    }
}
