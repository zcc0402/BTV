package com.bililitetv.ui

import android.app.Dialog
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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bililitetv.R
import com.bililitetv.model.CommentItem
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
        rootComment: CommentItem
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
            text = "💬 楼中楼回复 (${rootComment.replyCount})"
            textSize = 17f
            setTextColor(Color.parseColor("#F5F8FC"))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val hintTv = TextView(activity).apply {
            text = "按返回键回到评论列表"
            textSize = 12f
            setTextColor(Color.parseColor("#9AA7B8"))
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
            text = "${rootComment.author}  ·  👍 ${rootComment.likes}$timeStr"
            textSize = 13f
            setTextColor(Color.parseColor("#FB7299"))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val rootBody = TextView(activity).apply {
            text = rootComment.content
            textSize = 13.5f
            setLineSpacing(4f, 1f)
            setTextColor(Color.parseColor("#F0F5FC"))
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
        val btnLike = makeActionBtn(activity, "👍 点赞主评") {
            activity.lifecycleScope.launch {
                val ok = biliApi.likeComment(aid, rootComment.rpid)
                TvToast.show(activity, if (ok) "评论点赞成功" else "请先登录")
            }
        }
        actionRow.addView(btnLike, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
            marginEnd = dp(activity, 10)
        })
        if (rootComment.images.isNotEmpty()) {
            val btnImages = makeActionBtn(activity, "🖼 查看图片 (${rootComment.images.size}张)") {
                ImagePreviewDialog.show(activity, rootComment.images)
            }
            actionRow.addView(btnImages, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)).apply {
                marginEnd = dp(activity, 10)
            })
        }
        val btnClose = makeActionBtn(activity, "关闭") { dialog.dismiss() }
        actionRow.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 36)))
        root.addView(actionRow)

        val statusTv = TextView(activity).apply {
            text = if (rootComment.replyCount > 0) "正在加载楼中楼回复…" else "暂无楼中楼回复"
            textSize = 12.5f
            setTextColor(Color.parseColor("#9AA7B8"))
            setPadding(0, dp(activity, 4), 0, dp(activity, 6))
        }
        root.addView(statusTv)

        var currentPage = 1
        var isLoading = false
        var noMore = rootComment.replyCount <= 0

        lateinit var subAdapter: CommentAdapter
        fun loadPage(reset: Boolean) {
            if (isLoading || noMore) return
            isLoading = true
            activity.lifecycleScope.launch {
                val list = biliApi.fetchSubReplies(aid, rootComment.rpid, page = currentPage)
                if (!dialog.isShowing) return@launch
                isLoading = false
                if (list.isEmpty()) {
                    noMore = true
                    if (reset) statusTv.text = "暂无更多楼中楼回复"
                } else {
                    statusTv.text = "上下键翻阅全部回复（共 ${rootComment.replyCount} 条）"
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
            onNearEnd = { loadPage(reset = false) }
        )

        val rv = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = subAdapter
        }
        root.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 270)))

        dialog.setContentView(root)
        dialog.show()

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
            setTextColor(Color.parseColor("#F5F8FC"))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(activity, 14), 0, dp(activity, 14), 0)
            isFocusable = true
            setOnClickListener { onClick() }
        }
}
