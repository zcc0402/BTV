package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import android.graphics.Outline
import android.view.ViewOutlineProvider
import com.bililitetv.R
import com.bililitetv.databinding.ItemCommentBinding
import com.bililitetv.model.CommentItem
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.network.BiliApi
import com.bililitetv.util.CommentEmoteRenderer
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.TimeFormat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Apple tvOS Right-Edge Sub-Reply ("楼中楼") Sheet.
 * - Root comment + compact icon actions (赞 / 主页 / 扫码) is Item 0 inside the RecyclerView,
 *   so scrolling down to read sub-replies naturally scrolls the root comment off screen!
 * - Comment images are directly focusable & clickable (zero separate "查看图片" button).
 */
object CommentThreadDialog {

    private fun dp(activity: AppCompatActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    fun show(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        aid: Long,
        rootComment: CommentItem,
        onSeekSec: ((Int) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(activity, 18), dp(activity, 18), dp(activity, 18), dp(activity, 14))
        }

        // Slim header title only (no pinned root card, no pinned 4-button bar!)
        val titleTv = TextView(activity).apply {
            text = if (rootComment.replyCount > 0) "全部回复 (${rootComment.replyCount})" else "评论详情"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 12))
        }
        root.addView(titleTv)

        var currentPage = 1
        var isLoading = false
        var noMore = rootComment.replyCount <= 0
        var loadJob: Job? = null
        var qrJob: Job? = null

        lateinit var threadAdapter: ThreadRecyclerAdapter
        fun loadPage(reset: Boolean) {
            if (isLoading || noMore) return
            isLoading = true
            val reqPage = currentPage
            loadJob = activity.lifecycleScope.launch {
                val list = try {
                    runCatching {
                        biliApi.fetchSubReplies(aid, rootComment.rpid, page = reqPage)
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                    }.getOrNull()
                } finally {
                    isLoading = false
                }
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@launch
                if (list == null) {
                    TvToast.show(activity, "加载回复失败，请稍后重试")
                    return@launch
                }
                if (list.isEmpty()) {
                    noMore = true
                } else {
                    if (reset) threadAdapter.submitReplies(list) else threadAdapter.appendReplies(list)
                    currentPage = reqPage + 1
                    if (list.size < 15) noMore = true
                }
            }
        }

        threadAdapter = ThreadRecyclerAdapter(
            activity = activity,
            rootComment = rootComment,
            onLikeRoot = {
                activity.lifecycleScope.launch {
                    val ok = runCatching { biliApi.likeComment(aid, rootComment.rpid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(false)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        TvToast.show(activity, if (ok) "评论点赞成功" else "请先登录")
                    }
                }
            },
            onProfileRoot = {
                if (rootComment.mid > 0L) {
                    dialog.dismiss()
                    activity.startActivity(
                        Intent(activity, SpaceActivity::class.java).apply {
                            putExtra(SpaceActivity.EXTRA_MID, rootComment.mid)
                            putExtra(SpaceActivity.EXTRA_NAME, rootComment.author)
                        }
                    )
                }
            },
            onQrReplyRoot = {
                val replyUrl = "https://www.bilibili.com/video/av$aid#reply${rootComment.rpid}"
                qrJob?.cancel()
                qrJob = activity.lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.Default) { renderLinkQr(replyUrl, 300) }
                    if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@launch
                    TvDarkModal.showQrPrompt(
                        context = activity,
                        title = "手机扫码回复 @${rootComment.author}",
                        subtitle = "手机扫码直达该条评论并回复：\n\n$replyUrl",
                        qrBitmap = bmp
                    )
                }
            },
            onLinkClick = { link ->
                dialog.dismiss()
                openCommentLink(activity, biliApi, link, onSeekSec)
            },
            onSubClick = { sub ->
                activity.lifecycleScope.launch {
                    val ok = runCatching { biliApi.likeComment(aid, sub.rpid) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(false)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        TvToast.show(activity, if (ok) "已赞 ${sub.author} 的回复" else "请先登录")
                    }
                }
            },
            onAvatarClick = { item ->
                showCommenterActionDock(activity, biliApi, aid, item)
            },
            onImageClick = { item ->
                if (item.images.isNotEmpty()) ImagePreviewDialog.show(activity, item.images)
            },
            onNearEnd = { loadPage(reset = false) }
        )

        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = threadAdapter
            clipChildren = true
            clipToPadding = false
            setPadding(0, dp(activity, 2), 0, dp(activity, 12))
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        root.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.window?.let { win ->
            val params = win.attributes
            params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            params.width = dp(activity, 460)
            params.height = (activity.resources.displayMetrics.heightPixels - dp(activity, 32)).coerceAtLeast(dp(activity, 420))
            params.x = dp(activity, 16)
            params.dimAmount = 0.25f
            win.attributes = params
        }

        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                loadJob?.cancel()
                qrJob?.cancel()
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
        }
        activity.lifecycle.addObserver(lifecycleObserver)
        dialog.setOnDismissListener {
            loadJob?.cancel()
            qrJob?.cancel()
            activity.lifecycle.removeObserver(lifecycleObserver)
            TvToast.clearOverlayWindow(dialog.window)
        }
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown) {
            activity.lifecycle.removeObserver(lifecycleObserver)
            return
        }
        TvToast.setOverlayWindow(dialog.window)
        if (rootComment.previewReplies.isNotEmpty()) {
            threadAdapter.submitReplies(rootComment.previewReplies)
        }
        if (rootComment.replyCount > 0) {
            loadPage(reset = true)
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                val f = dialog.currentFocus
                val next = f?.focusSearch(View.FOCUS_LEFT)
                if (next == null) {
                    dialog.dismiss()
                    return@setOnKeyListener true
                }
            }
            false
        }
        rv.post {
            if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@post
            val startPos = if (threadAdapter.itemCount > 1) 1 else 0
            rv.findViewHolderForAdapterPosition(startPos)?.itemView?.requestFocus() ?: rv.requestFocus()
        }
    }

    private class ThreadRecyclerAdapter(
        private val activity: AppCompatActivity,
        private val rootComment: CommentItem,
        private val onLikeRoot: () -> Unit,
        private val onProfileRoot: () -> Unit,
        private val onQrReplyRoot: () -> Unit,
        private val onLinkClick: (CommentLink) -> Unit,
        private val onSubClick: (CommentItem) -> Unit,
        private val onAvatarClick: (CommentItem) -> Unit,
        private val onImageClick: (CommentItem) -> Unit,
        private val onNearEnd: () -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_ROOT = 0
            private const val TYPE_REPLY = 1
            private val VIP_PINK = Color.parseColor("#FF22D3EE")
            private val NORMAL_AUTHOR = Color.parseColor("#FFF5F5F7")
        }

        private val replies = mutableListOf<CommentItem>()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long =
            if (position == 0) -1L else (replies.getOrNull(position - 1)?.rpid?.takeIf { it > 0L } ?: position.toLong())

        fun submitReplies(list: List<CommentItem>) {
            replies.clear()
            replies.addAll(list)
            notifyDataSetChanged()
        }

        fun appendReplies(more: List<CommentItem>) {
            val existing = replies.mapTo(HashSet()) { it.rpid }
            val unique = more.filter { it.rpid == 0L || existing.add(it.rpid) }
            if (unique.isEmpty()) return
            val start = replies.size + 1
            replies.addAll(unique)
            notifyItemRangeInserted(start, unique.size)
        }

        override fun getItemViewType(position: Int): Int = if (position == 0) TYPE_ROOT else TYPE_REPLY

        override fun getItemCount(): Int = 1 + replies.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == TYPE_ROOT) {
                RootHolder(buildRootHeaderView(parent))
            } else {
                val b = ItemCommentBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                ReplyHolder(b)
            }
        }

        private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

        private fun makeIconBtn(iconRes: Int, desc: String, onClick: () -> Unit): ImageButton =
            ImageButton(activity).apply {
                setImageResource(iconRes)
                contentDescription = desc
                setBackgroundResource(R.drawable.ctrl_quick_pill_bg)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(7), dp(7), dp(7), dp(7))
                isFocusable = true
                setOnClickListener { onClick() }
            }

        private fun buildRootHeaderView(parent: ViewGroup): View {
            val wrap = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }

            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.comment_sub_box_bg)
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }

            // Top row: author + VIP + compact icon-only actions (赞 / 主页 / 扫码)
            val topRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val authorTv = TextView(parent.context).apply {
                val vipStr = if (rootComment.isVip) " · ${rootComment.vipLabel.ifBlank { "大会员" }}" else ""
                text = "${rootComment.author}$vipStr"
                textSize = 13.5f
                setTextColor(if (rootComment.isVip) VIP_PINK else Color.WHITE)
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            topRow.addView(authorTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val iconSize = dp(32)
            topRow.addView(makeIconBtn(R.drawable.ic_tv_thumb_up, "点赞主评", onLikeRoot),
                LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = dp(6) })
            if (rootComment.mid > 0L) {
                topRow.addView(makeIconBtn(R.drawable.ic_tv_user, "TA的主页", onProfileRoot),
                    LinearLayout.LayoutParams(iconSize, iconSize).apply { marginEnd = dp(6) })
            }
            topRow.addView(makeIconBtn(R.drawable.ic_tv_qr, "扫码回复", onQrReplyRoot),
                LinearLayout.LayoutParams(iconSize, iconSize))
            card.addView(topRow)

            // Body with inline Bilibili emotes
            val bodyTv = TextView(parent.context).apply {
                textSize = 13.5f
                setLineSpacing(4f, 1f)
                setTextColor(Color.parseColor("#F2F2F7"))
                setPadding(0, dp(8), 0, 0)
            }
            CommentEmoteRenderer.bind(bodyTv, rootComment.content, rootComment.emotes, rootComment.rpid)
            card.addView(bodyTv)

            // Direct-focusable clean image thumbnail if root comment has images
            if (rootComment.images.isNotEmpty()) {
                val imgWrap = android.widget.FrameLayout(parent.context).apply {
                    setBackgroundResource(R.drawable.comment_thumb_focus_bg)
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { onImageClick(rootComment) }
                }
                val thumb = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    load(ImageUrlOptimizer.forCommentThumb(rootComment.images.first().url)) {
                        size(360, 360)
                        crossfade(true)
                    }
                }
                imgWrap.addView(thumb, android.widget.FrameLayout.LayoutParams(dp(96), dp(60)))
                if (rootComment.images.size > 1) {
                    val badge = TextView(parent.context).apply {
                        text = "${rootComment.images.size}图"
                        textSize = 10f
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.parseColor("#B8000000"))
                        setPadding(dp(5), dp(1), dp(5), dp(1))
                    }
                    imgWrap.addView(
                        badge,
                        android.widget.FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM or Gravity.END
                        ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
                    )
                }
                card.addView(
                    imgWrap,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    }
                )
            }

            // Optional clickable link pill
            rootComment.links.firstOrNull()?.let { firstLink ->
                val linkTv = TextView(parent.context).apply {
                    text = firstLink.label
                    textSize = 12f
                    setTextColor(Color.parseColor("#64D2FF"))
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    setBackgroundResource(R.drawable.comment_thumb_focus_bg)
                    isFocusable = true
                    isClickable = true
                    setOnClickListener { onLinkClick(firstLink) }
                }
                card.addView(
                    linkTv,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    }
                )
            }

            // Compact footer row: Time · IP on left, Like icon + count on right
            val metaRow = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            val metaParts = mutableListOf<String>()
            val relT = TimeFormat.relativeTime(rootComment.ctimeSec)
            if (relT.isNotBlank()) metaParts.add(relT)
            if (rootComment.ipLocation.isNotBlank()) metaParts.add(rootComment.ipLocation)
            val metaTv = TextView(parent.context).apply {
                text = metaParts.joinToString(" · ")
                textSize = 11f
                setTextColor(Color.parseColor("#9CA3AF"))
            }
            metaRow.addView(metaTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (rootComment.likes > 0) {
                val likeColor = if (rootComment.upLiked) VIP_PINK else Color.parseColor("#9CA3AF")
                val likeIv = ImageView(parent.context).apply {
                    setImageResource(R.drawable.ic_tv_thumb_up)
                    setColorFilter(likeColor)
                }
                val likeTv = TextView(parent.context).apply {
                    text = if (rootComment.likes >= 10000) "%.1f万".format(rootComment.likes / 10000.0).replace(".0万", "万") else rootComment.likes.toString()
                    textSize = 11f
                    setTextColor(likeColor)
                    setPadding(dp(4), 0, 0, 0)
                }
                metaRow.addView(likeIv, LinearLayout.LayoutParams(dp(12), dp(12)))
                metaRow.addView(likeTv)
            }
            card.addView(metaRow)
            wrap.addView(card)

            val subLabel = TextView(parent.context).apply {
                text = if (rootComment.replyCount > 0) "相关回复" else "暂无回复"
                textSize = 12f
                setTextColor(Color.parseColor("#8E8E93"))
                setPadding(dp(4), dp(10), dp(4), 0)
            }
            wrap.addView(subLabel)
            return wrap
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is ReplyHolder) {
                val item = replies[position - 1]
                val b = holder.binding
                b.tvCommentAvatarInitial.text = item.author.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "U"
                if (item.avatar.isNotBlank()) {
                    b.ivCommentAvatar.visibility = View.VISIBLE
                    if (!b.ivCommentAvatar.clipToOutline) {
                        b.ivCommentAvatar.outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(v: View, outline: Outline) {
                                outline.setOval(0, 0, v.width, v.height)
                            }
                        }
                        b.ivCommentAvatar.clipToOutline = true
                    }
                    b.ivCommentAvatar.load(ImageUrlOptimizer.forAvatar(item.avatar)) {
                        size(120, 120)
                        crossfade(false)
                        allowRgb565(true)
                    }
                } else {
                    b.ivCommentAvatar.setImageDrawable(null)
                    b.ivCommentAvatar.visibility = View.GONE
                }
                b.layoutCommentAvatar.setOnClickListener { onAvatarClick(item) }
                val lvTag = if (item.level > 0) "  LV${item.level}" else ""
                b.tvCommentAuthor.text = "${item.author}$lvTag"
                b.tvCommentAuthor.setTextColor(if (item.isVip) VIP_PINK else NORMAL_AUTHOR)
                if (item.isVip) {
                    b.tvCommentVipBadge.visibility = View.VISIBLE
                    b.tvCommentVipBadge.text = item.vipLabel.ifBlank { "大会员" }
                } else {
                    b.tvCommentVipBadge.visibility = View.GONE
                }
                CommentEmoteRenderer.bind(b.tvCommentBody, item.content, item.emotes, item.rpid)
                b.tvCommentLinks.visibility = View.GONE
                val metaParts = mutableListOf<String>()
                val relT = TimeFormat.relativeTime(item.ctimeSec)
                if (relT.isNotBlank()) metaParts.add(relT)
                if (item.ipLocation.isNotBlank()) metaParts.add(item.ipLocation)
                b.tvCommentLikes.text = metaParts.joinToString(" · ")
                val hasLikes = item.likes > 0
                if (hasLikes) {
                    val likeColor = if (item.upLiked) VIP_PINK else Color.parseColor("#9CA3AF")
                    b.ivCommentLikeIcon.visibility = View.VISIBLE
                    b.tvCommentLikeCount.visibility = View.VISIBLE
                    b.tvCommentLikeCount.text = if (item.likes >= 10000) "%.1f万".format(item.likes / 10000.0).replace(".0万", "万") else item.likes.toString()
                    b.tvCommentLikeCount.setTextColor(likeColor)
                    b.ivCommentLikeIcon.setColorFilter(likeColor)
                } else {
                    b.ivCommentLikeIcon.visibility = View.GONE
                    b.tvCommentLikeCount.visibility = View.GONE
                }
                b.layoutCommentMetaRow.visibility = if (metaParts.isEmpty() && !hasLikes) View.GONE else View.VISIBLE
                if (item.images.isNotEmpty()) {
                    b.layoutCommentImages.visibility = View.VISIBLE
                    b.ivCommentThumb.load(ImageUrlOptimizer.forCommentThumb(item.images.first().url)) {
                        size(360, 360)
                        crossfade(true)
                    }
                    if (item.images.size > 1) {
                        b.tvCommentImageBadge.visibility = View.VISIBLE
                        b.tvCommentImageBadge.text = "${item.images.size}图"
                    } else {
                        b.tvCommentImageBadge.visibility = View.GONE
                    }
                    b.layoutCommentImages.setOnClickListener { onImageClick(item) }
                } else {
                    b.layoutCommentImages.visibility = View.GONE
                    b.layoutCommentImages.setOnClickListener(null)
                }
                b.layoutPreviewReplies.visibility = View.GONE
                b.root.setOnClickListener { onSubClick(item) }
                if (position >= itemCount - 4) onNearEnd()
            }
        }

        class RootHolder(view: View) : RecyclerView.ViewHolder(view)
        class ReplyHolder(val binding: ItemCommentBinding) : RecyclerView.ViewHolder(binding.root)
    }

    /**
     * iOS-style bottom floating action dock triggered when clicking a commenter's avatar.
     */
    fun showCommenterActionDock(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        aid: Long,
        comment: CommentItem,
        onOpenReplies: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        if (comment.mid > 0L) {
            actions.add("进入主页" to {
                activity.startActivity(
                    Intent(activity, SpaceActivity::class.java).apply {
                        putExtra(SpaceActivity.EXTRA_MID, comment.mid)
                        putExtra(SpaceActivity.EXTRA_NAME, comment.author)
                    }
                )
            })
            actions.add("关注 TA" to {
                activity.lifecycleScope.launch {
                    val ok = runCatching { biliApi.modifyFollow(comment.mid, true) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrDefault(false)
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        TvToast.show(activity, if (ok) "已关注 ${comment.author}" else "关注失败或未登录")
                    }
                }
            })
        }
        actions.add("点赞评论" to {
            activity.lifecycleScope.launch {
                val ok = runCatching { biliApi.likeComment(aid, comment.rpid) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(false)
                if (!activity.isFinishing && !activity.isDestroyed) {
                    TvToast.show(activity, if (ok) "评论点赞成功" else "请先登录")
                }
            }
        })
        if (onOpenReplies != null && comment.replyCount > 0) {
            actions.add("展开回复 (${comment.replyCount})" to { onOpenReplies() })
        }
        if (actions.isEmpty()) return

        TvDarkModal.showBottomActionDock(
            context = activity,
            title = comment.author.ifBlank { "B 站用户" },
            subtitle = if (comment.level > 0) "LV${comment.level}" else "",
            items = actions.map { it.first },
            initialSelectedIndex = 0
        ) { which ->
            actions.getOrNull(which)?.second?.invoke()
        }
    }

    private fun openCommentLink(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        link: CommentLink,
        onSeekSec: ((Int) -> Unit)?
    ) {
        when (link.type) {
            CommentLinkType.TIMESTAMP -> {
                val sec = link.target.toIntOrNull() ?: 0
                if (onSeekSec != null) {
                    onSeekSec(sec)
                } else {
                    TvToast.show(activity, "进入播放后可空降至 ${link.label}")
                }
            }
            CommentLinkType.VIDEO -> {
                activity.startActivity(
                    Intent(activity, DetailActivity::class.java).apply {
                        putExtra(DetailActivity.EXTRA_BVID, link.target)
                    }
                )
            }
            CommentLinkType.SPACE -> {
                val mid = link.target.toLongOrNull() ?: 0L
                if (mid > 0L) {
                    activity.startActivity(
                        Intent(activity, SpaceActivity::class.java).apply {
                            putExtra(SpaceActivity.EXTRA_MID, mid)
                            putExtra(SpaceActivity.EXTRA_NAME, link.label)
                        }
                    )
                }
            }
            CommentLinkType.LIVE -> {
                val roomId = link.target.toLongOrNull() ?: 0L
                if (roomId > 0L) {
                    activity.startActivity(
                        Intent(activity, LivePlayerActivity::class.java).apply {
                            putExtra(LivePlayerActivity.EXTRA_ROOM_ID, roomId)
                            putExtra(LivePlayerActivity.EXTRA_TITLE, link.label)
                        }
                    )
                }
            }
            CommentLinkType.ARTICLE, CommentLinkType.DYNAMIC -> {
                ArticleReaderDialog.show(activity, biliApi, link)
            }
            CommentLinkType.WEB -> {
                activity.lifecycleScope.launch {
                    val bmp = withContext(Dispatchers.Default) { renderLinkQr(link.url, 300) }
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    TvDarkModal.showQrPrompt(
                        context = activity,
                        title = link.label,
                        subtitle = "电视端不便打开外部网页，请手机扫码查看：\n\n${link.url}",
                        qrBitmap = bmp
                    )
                }
            }
        }
    }

    private fun renderLinkQr(content: String, sizePx: Int): Bitmap? = runCatching {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }.getOrNull()
}
