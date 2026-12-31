package com.bililitetv.ui

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.bililitetv.R
import com.bililitetv.util.DownloadProgress
import com.bililitetv.util.ReleaseInfo
import com.bililitetv.util.UpdateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Apple tvOS-styled in-app update dialog with a guaranteed-visible custom fixed horizontal
 * progress bar (no ClipDrawable OEM glitches), verified route badge, live speed/size readout,
 * optional "skip this version" action for auto-prompts, and cooperative cancellation.
 */
object UpdateProgressDialog {

    private var activeDialog: Dialog? = null
    private var activeActivityRef: java.lang.ref.WeakReference<AppCompatActivity>? = null

    private fun dp(activity: AppCompatActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun formatMb(bytes: Long): String =
        if (bytes <= 0L) "--" else String.format("%.1f MB", bytes / (1024.0 * 1024.0))

    fun show(
        activity: AppCompatActivity,
        release: ReleaseInfo,
        isAutoPrompt: Boolean = false,
        onSkipVersion: ((String) -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (isAutoPrompt && !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val existing = activeDialog
        if (existing?.isShowing == true) {
            if (!isAutoPrompt && activeActivityRef?.get() !== activity) {
                runCatching { existing.dismiss() }
            } else {
                return
            }
        }

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        // Assigned after dialog.show() succeeds below to avoid stale references if show() fails

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(activity, 26), dp(activity, 22), dp(activity, 26), dp(activity, 22))
            minimumWidth = dp(activity, 540)
        }

        // Header row: title + verified route badge
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(activity).apply {
            text = "发现新版本 v${release.versionName}"
            textSize = 19f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        val curVer = UpdateManager.getCurrentVersionName(activity)
        val sizePart = if (release.assetSizeBytes > 0L) " · 安装包 ${formatMb(release.assetSizeBytes)}" else ""
        val subTv = TextView(activity).apply {
            text = "当前 v$curVer$sizePart"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8E8E93"))
            setPadding(0, dp(activity, 3), 0, 0)
        }
        titleCol.addView(titleTv)
        titleCol.addView(subTv)

        val hasVerified = release.verifiedRouteLabel.isNotBlank()
        val routeBadge = TextView(activity).apply {
            text = if (hasVerified) "已探活 · ${release.verifiedRouteLabel}" else "待下载"
            textSize = 11.5f
            setTextColor(if (hasVerified) Color.parseColor("#22D3EE") else Color.parseColor("#E5E5EA"))
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            background = GradientDrawable().apply {
                setColor(if (hasVerified) Color.parseColor("#2A22D3EE") else Color.parseColor("#26FFFFFF"))
                cornerRadius = dp(activity, 99).toFloat()
            }
        }
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(routeBadge)
        root.addView(headerRow)

        // Scrollable changelog box
        val notesScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            setBackgroundResource(R.drawable.comment_sub_box_bg)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
        }
        val notesTv = TextView(activity).apply {
            text = release.notes.ifBlank { "常规改进与问题修复" }
            textSize = 13f
            setLineSpacing(5f, 1f)
            setTextColor(Color.parseColor("#D1D1D6"))
        }
        notesScroll.addView(notesTv)
        root.addView(
            notesScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 136)).apply {
                topMargin = dp(activity, 14)
            }
        )

        // Fixed progress section (always rendered cleanly)
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusTv = TextView(activity).apply {
            text = if (hasVerified) {
                "更新包已探测可用，点击「立即下载更新」开始下载"
            } else {
                "支持多线路自动切换与 APK 完整性校验"
            }
            textSize = 12.5f
            setTextColor(Color.parseColor("#D1D1D6"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val percentTv = TextView(activity).apply {
            text = "0%"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
            setPadding(dp(activity, 10), 0, 0, 0)
        }
        statusRow.addView(statusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(percentTv)
        root.addView(
            statusRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 16)
            }
        )

        // Custom fixed horizontal progress bar (FrameLayout track + solid gradient fill View)
        val barHeightPx = dp(activity, 10)
        val barRadius = dp(activity, 5).toFloat()
        val progressTrack = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2AFFFFFF"))
                cornerRadius = barRadius
            }
        }
        val progressFill = View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#FF22D3EE"), Color.parseColor("#FF67E8F9"))
            ).apply {
                cornerRadius = barRadius
            }
        }
        progressTrack.addView(progressFill, FrameLayout.LayoutParams(0, barHeightPx))
        root.addView(
            progressTrack,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, barHeightPx).apply {
                topMargin = dp(activity, 8)
            }
        )

        var lastPercent = 0
        fun renderBarWidth(pct: Int) {
            lastPercent = pct.coerceIn(0, 100)
            val trackW = progressTrack.width
            if (trackW > 0) {
                val targetW = if (lastPercent == 0) 0 else ((trackW * lastPercent) / 100).coerceAtLeast(barHeightPx)
                val lp = progressFill.layoutParams
                if (lp.width != targetW) {
                    lp.width = targetW
                    progressFill.layoutParams = lp
                }
            }
        }
        progressTrack.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            renderBarWidth(lastPercent)
        }

        val statsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bytesTv = TextView(activity).apply {
            text = if (release.assetSizeBytes > 0L) "0.0 MB / ${formatMb(release.assetSizeBytes)}" else "准备就绪"
            textSize = 12f
            setTextColor(Color.parseColor("#9AA4B4"))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val speedTv = TextView(activity).apply {
            text = if (hasVerified) "线路已就绪" else "-- MB/s"
            textSize = 12f
            setTextColor(Color.parseColor("#9AA4B4"))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        statsRow.addView(bytesTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statsRow.addView(speedTv)
        root.addView(
            statsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 7)
            }
        )

        // Buttons row
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val btnPrimary = Button(activity).apply {
            text = "立即下载更新"
            isAllCaps = false
            textSize = 13.5f
            setTextColor(ContextCompat.getColorStateList(activity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(activity, 20), 0, dp(activity, 20), 0)
            isFocusable = true
        }
        val btnSkip = if (isAutoPrompt && onSkipVersion != null) {
            Button(activity).apply {
                text = "跳过此版本"
                isAllCaps = false
                textSize = 13.5f
                setTextColor(ContextCompat.getColorStateList(activity, R.color.pill_text_color))
                setBackgroundResource(R.drawable.btn_focus_bg)
                setPadding(dp(activity, 16), 0, dp(activity, 16), 0)
                isFocusable = true
            }
        } else null
        val btnCancel = Button(activity).apply {
            text = if (isAutoPrompt) "稍后提醒" else "稍后再说"
            isAllCaps = false
            textSize = 13.5f
            setTextColor(ContextCompat.getColorStateList(activity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(activity, 18), 0, dp(activity, 18), 0)
            isFocusable = true
        }
        btnRow.addView(
            btnPrimary,
            LinearLayout.LayoutParams(0, dp(activity, 42), 1f).apply { marginEnd = dp(activity, 10) }
        )
        if (btnSkip != null) {
            btnRow.addView(
                btnSkip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 42)).apply {
                    marginEnd = dp(activity, 10)
                }
            )
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 42)))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 18)
            }
        )

        var downloadJob: Job? = null
        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                downloadJob?.cancel()
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
        }
        activity.lifecycle.addObserver(lifecycleObserver)
        dialog.setOnDismissListener {
            activity.lifecycle.removeObserver(lifecycleObserver)
            TvToast.clearOverlayWindow(dialog.window)
            downloadJob?.cancel()
            if (activeDialog === dialog) {
                activeDialog = null
                activeActivityRef = null
            }
        }

        fun applyProgress(p: DownloadProgress) {
            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return
            renderBarWidth(p.percent)
            percentTv.text = "${p.percent}%"
            statusTv.text = p.statusMessage
            routeBadge.text = p.routeLabel
            if (p.routeLabel.contains("镜像") || p.routeLabel == "校验通过" ||
                p.routeLabel.contains("直连") || p.routeLabel.contains("已探活") ||
                p.routeLabel.contains("线程") || p.downloadedBytes > 0L
            ) {
                routeBadge.setTextColor(Color.parseColor("#22D3EE"))
                (routeBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#2A22D3EE"))
            }
            if (p.totalBytes > 0L) {
                bytesTv.text = "${formatMb(p.downloadedBytes)} / ${formatMb(p.totalBytes)}"
            } else if (p.downloadedBytes > 0L) {
                bytesTv.text = formatMb(p.downloadedBytes)
            }
            speedTv.text = if (p.speedBytesPerSec >= 1024L * 100L) {
                String.format("%.1f MB/s", p.speedBytesPerSec / (1024.0 * 1024.0))
            } else if (p.speedBytesPerSec > 0L) {
                "${(p.speedBytesPerSec / 1024L).coerceAtLeast(1L)} KB/s"
            } else if (p.percent >= 100) {
                "校验完成"
            } else {
                "连接中…"
            }
        }

        btnPrimary.setOnClickListener {
            if (downloadJob?.isActive == true) return@setOnClickListener
            dialog.setCancelable(false)
            btnPrimary.isEnabled = false
            btnPrimary.isFocusable = false
            btnPrimary.text = "下载中…"
            btnSkip?.visibility = View.GONE
            btnCancel.text = "取消下载"
            renderBarWidth(0)
            percentTv.text = "0%"
            bytesTv.text = ""
            speedTv.text = "连接中…"
            statusTv.text = "正在连接下载线路…"
            routeBadge.text = "准备中"
            routeBadge.setTextColor(Color.parseColor("#22D3EE"))
            (routeBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#2A22D3EE"))
            btnCancel.requestFocus()
            downloadJob = activity.lifecycleScope.launch {
                try {
                    val res = UpdateManager.downloadAndInstall(activity, release) { p ->
                        applyProgress(p)
                    }
                    if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@launch
                    res.onSuccess {
                        dialog.setCancelable(true)
                        dialog.dismiss()
                    }.onFailure { err ->
                        dialog.setCancelable(true)
                        btnPrimary.isEnabled = true
                        btnPrimary.isFocusable = true
                        btnPrimary.text = "重试下载"
                        btnCancel.text = "关闭"
                        statusTv.text = err.message ?: "下载失败"
                        routeBadge.text = "下载失败"
                        routeBadge.setTextColor(Color.parseColor("#FF453A"))
                        (routeBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#2AFF453A"))
                        btnPrimary.requestFocus()
                    }
                } catch (_: CancellationException) {
                    dialog.setCancelable(true)
                }
            }
        }

        btnSkip?.setOnClickListener {
            onSkipVersion?.invoke(release.versionName)
            dialog.dismiss()
            TvToast.show(activity, "已跳过 v${release.versionName}，后续仍可在设置中手动更新")
        }

        btnCancel.setOnClickListener {
            downloadJob?.cancel()
            dialog.setCancelable(true)
            dialog.dismiss()
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_UP -> {
                    notesScroll.smoothScrollBy(0, -dp(activity, 72))
                    true
                }
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> {
                    notesScroll.smoothScrollBy(0, dp(activity, 72))
                    true
                }
                else -> false
            }
        }

        dialog.setContentView(root)
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown || !dialog.isShowing) {
            activity.lifecycle.removeObserver(lifecycleObserver)
            return
        }
        activeDialog = dialog
        activeActivityRef = java.lang.ref.WeakReference(activity)
        TvToast.setOverlayWindow(dialog.window)
        btnPrimary.requestFocus()
    }
}
