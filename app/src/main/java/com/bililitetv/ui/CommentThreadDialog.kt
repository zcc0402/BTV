package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bililitetv.R
import android.graphics.Bitmap
import com.bililitetv.model.CommentItem
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.bililitetv.network.BiliApi
import com.bililitetv.util.TimeFormat
import kotlinx.coroutines.launch

/**
 * Dedicated TV-friendly nested sub-replies ("楼中楼") reader dialog.
 * Replaces deep plain-text alert popups with a smooth focusable RecyclerView + pagination.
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
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(activity, 22), dp(activity, 18), dp(activity, 22), dp(activity, 18))
            minimumWidth = dp(activity, 560)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(activity).apply {
            text = "全部回复 (${rootComment.replyCount})"
            textSize = 17f
            setTextColor(Color.parseColor("#FFFFFF"))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val hintTv = TextView(activity).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#8E8E93"))
        }
        headerRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(hintTv)
        root.addView(headerRow)

        // Root comment highlight card
        val rootCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.comment_sub_box_bg)
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
        }
        val rootMeta = TextView(activity).apply {
            val timeStr = TimeFormat.relativeTime(rootComment.ctimeSec).let { if (it.isNotBlank()) " · $it" else "" }
            text = "${rootComment.author}  ·  赞 ${rootComment.likes}$timeStr"
            textSize = 13f
            setTextColor(Color.parseColor("#FF375F"))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val rootBody = TextView(activity).apply {
            text = rootComment.content
            textSize = 13.5f
            setLineSpacing(4f, 1f)
            setTextColor(Color.parseColor("#F2F2F7"))
            setPadding(0, dp(activity, 4), 0, 0)
        }
        rootCard.addView(rootMeta)
        rootCard.addView(rootBody)
        root.addView(
            rootCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 10)
            }
        )

        // Action pills row
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 10), 0, dp(activity, 10))
        }
        val btnLike = makeActionBtn(activity, "点赞主评") {
            activity.lifecycleScope.launch {
                val ok = biliApi.likeComment(aid, rootComment.rpid)
                TvToast.show(activity, if (ok) "评论点赞成功" else "请先登录")
            }
        }
        actionRow.addView(btnLike, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
            marginEnd = dp(activity, 10)
        })
        if (rootComment.images.isNotEmpty()) {
            val btnImages = makeActionBtn(activity, "查看图片 (${rootComment.images.size}张)") {
                ImagePreviewDialog.show(activity, rootComment.images)
            }
            actionRow.addView(btnImages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
                marginEnd = dp(activity, 10)
            })
        }
        if (rootComment.links.isNotEmpty()) {
            val linkLabel = if (rootComment.links.size == 1) rootComment.links.first().label else "相关链接 (${rootComment.links.size})"
            val btnLinks = makeActionBtn(activity, linkLabel) {
                if (rootComment.links.size == 1) {
                    dialog.dismiss()
                    openCommentLink(activity, biliApi, rootComment.links.first(), onSeekSec)
                } else {
                    showCommentLinksDock(activity, biliApi, rootComment.links, onSeekSec) { dialog.dismiss() }
                }
            }
            actionRow.addView(btnLinks, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
                marginEnd = dp(activity, 10)
            })
        }
        if (rootComment.mid > 0L) {
            val btnProfile = makeActionBtn(activity, "TA 的主页") {
                dialog.dismiss()
                activity.startActivity(
                    Intent(activity, SpaceActivity::class.java).apply {
                        putExtra(SpaceActivity.EXTRA_MID, rootComment.mid)
                        putExtra(SpaceActivity.EXTRA_NAME, rootComment.author)
                    }
                )
            }
            actionRow.addView(btnProfile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
                marginEnd = dp(activity, 10)
            })
        }
        val btnQrReply = makeActionBtn(activity, "扫码回复") {
            val replyUrl = "https://www.bilibili.com/video/av$aid#reply${rootComment.rpid}"
            TvDarkModal.showQrPrompt(
                context = activity,
                title = "手机扫码回复 @${rootComment.author}",
                subtitle = "手机扫码直达该条评论并回复：\n\n$replyUrl",
                qrBitmap = renderLinkQr(replyUrl, 300)
            )
        }
        actionRow.addView(btnQrReply, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
            marginEnd = dp(activity, 10)
        })
        val btnClose = makeActionBtn(activity, "关闭") { dialog.dismiss() }
        actionRow.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)))
        root.addView(actionRow)

        val statusTv = TextView(activity).apply {
            text = if (rootComment.replyCount > 0) "加载中…" else "暂无回复"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8E8E93"))
            setPadding(0, dp(activity, 4), 0, dp(activity, 6))
        }
        root.addView(statusTv)

        var currentPage = 1
        var isLoading = false
        var noMore = rootComment.replyCount <= 0
        var loadJob: kotlinx.coroutines.Job? = null
        dialog.setOnDismissListener { loadJob?.cancel() }

        lateinit var subAdapter: CommentAdapter
        fun loadPage(reset: Boolean) {
            if (isLoading || noMore) return
            isLoading = true
            loadJob = activity.lifecycleScope.launch {
                val list = biliApi.fetchSubReplies(aid, rootComment.rpid, page = currentPage)
                if (!dialog.isShowing) return@launch
                isLoading = false
                if (list.isEmpty()) {
                    noMore = true
                    if (reset) statusTv.text = "暂无更多回复"
                } else {
                    statusTv.text = "共 ${rootComment.replyCount} 条回复"
                    if (reset) subAdapter.submit(list) else subAdapter.append(list)
                    currentPage += 1
                    if (list.size < 15) noMore = true
                }
            }
        }

        subAdapter = CommentAdapter(
            onCommentClick = { sub ->
                activity.lifecycleScope.launch {
                    val ok = biliApi.likeComment(aid, sub.rpid)
                    TvToast.show(activity, if (ok) "已赞 ${sub.author} 的回复" else "请先登录")
                }
            },
            onAvatarClick = { sub ->
                showCommenterActionDock(activity, biliApi, aid, sub)
            },
            onNearEnd = { loadPage(reset = false) }
        )

        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = subAdapter
        }
        root.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 270)))

        dialog.setContentView(root)
        val act = activity as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        runCatching { dialog.show() }

        if (rootComment.previewReplies.isNotEmpty()) {
            subAdapter.submit(rootComment.previewReplies)
        }
        if (rootComment.replyCount > 0) {
            loadPage(reset = true)
            rv.post { rv.requestFocus() }
        } else {
            btnLike.requestFocus()
        }
    }

    private fun makeActionBtn(activity: AppCompatActivity, label: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 12.5f
            setTextColor(ContextCompat.getColorStateList(activity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(activity, 14), 0, dp(activity, 14), 0)
            isFocusable = true
            setOnClickListener { onClick() }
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
        val actions = mutableListOf<String>()
        val handlers = mutableListOf<() -> Unit>()

        if (comment.mid > 0L) {
            actions.add("进入 TA 的主页")
            handlers.add {
                activity.startActivity(
                    Intent(activity, SpaceActivity::class.java).apply {
                        putExtra(SpaceActivity.EXTRA_MID, comment.mid)
                        putExtra(SpaceActivity.EXTRA_NAME, comment.author)
                    }
                )
            }
            actions.add("关注 TA")
            handlers.add {
                activity.lifecycleScope.launch {
                    val ok = biliApi.modifyFollow(comment.mid, follow = true)
                    TvToast.show(activity, if (ok) "已关注 ${comment.author}" else "关注失败或未登录")
                }
            }
        }
        actions.add("点赞该评论")
        handlers.add {
            activity.lifecycleScope.launch {
                val ok = biliApi.likeComment(aid, comment.rpid)
                TvToast.show(activity, if (ok) "已赞 ${comment.author} 的评论" else "请先登录")
            }
        }
        if (comment.links.isNotEmpty()) {
            val lTitle = if (comment.links.size == 1) comment.links.first().label else "打开链接 (${comment.links.size})"
            actions.add(lTitle)
            handlers.add {
                if (comment.links.size == 1) {
                    openCommentLink(activity, biliApi, comment.links.first(), onSeekSec = null)
                } else {
                    showCommentLinksDock(activity, biliApi, comment.links, onSeekSec = null)
                }
            }
        }
        if (onOpenReplies != null && comment.replyCount > 0) {
            actions.add("展开回复 (${comment.replyCount})")
            handlers.add { onOpenReplies() }
        }

        val sub = if (comment.level > 0) "LV${comment.level}" else ""
        TvDarkModal.showBottomActionDock(
            context = activity,
            title = comment.author.ifBlank { "评论用户" },
            subtitle = sub,
            items = actions
        ) { which ->
            handlers.getOrNull(which)?.invoke()
        }
    }

    fun showCommentLinksDock(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        links: List<CommentLink>,
        onSeekSec: ((Int) -> Unit)? = null,
        onBeforeNavigate: (() -> Unit)? = null
    ) {
        if (links.isEmpty()) return
        TvDarkModal.showBottomActionDock(
            context = activity,
            title = "评论链接",
            subtitle = "稿件·专栏·动态原生阅读 · 外链扫码",
            items = links.map { it.label }
        ) { idx ->
            val link = links.getOrNull(idx) ?: return@showBottomActionDock
            onBeforeNavigate?.invoke()
            openCommentLink(activity, biliApi, link, onSeekSec)
        }
    }

    fun openCommentLink(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        link: CommentLink,
        onSeekSec: ((Int) -> Unit)? = null
    ) {
        when (link.type) {
            CommentLinkType.VIDEO -> {
                activity.startActivity(
                    Intent(activity, DetailActivity::class.java).apply {
                        putExtra(DetailActivity.EXTRA_BVID, link.target)
                        putExtra(DetailActivity.EXTRA_TITLE, link.label)
                    }
                )
            }
            CommentLinkType.TIMESTAMP -> {
                val sec = link.target.toIntOrNull() ?: 0
                if (onSeekSec != null) {
                    onSeekSec(sec)
                    TvToast.show(activity, "已${link.label}")
                } else {
                    TvToast.show(activity, "请在播放页评论栏中使用空降")
                }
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
                val rid = link.target.toLongOrNull() ?: 0L
                if (rid > 0L) {
                    activity.startActivity(
                        Intent(activity, LivePlayerActivity::class.java).apply {
                            putExtra(LivePlayerActivity.EXTRA_ROOM_ID, rid)
                            putExtra(LivePlayerActivity.EXTRA_TITLE, link.label)
                        }
                    )
                }
            }
            CommentLinkType.ARTICLE, CommentLinkType.DYNAMIC -> {
                ArticleReaderDialog.show(activity, biliApi, link)
            }
            CommentLinkType.WEB -> {
                val qrUrl = link.url.ifBlank { link.target }
                activity.lifecycleScope.launch {
                    val qr = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        renderLinkQr(qrUrl, 300)
                    }
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        TvDarkModal.showQrPrompt(
                            context = activity,
                            title = link.label,
                            subtitle = "手机扫码接力查看原网页：\n\n$qrUrl",
                            qrBitmap = qr
                        )
                    }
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
