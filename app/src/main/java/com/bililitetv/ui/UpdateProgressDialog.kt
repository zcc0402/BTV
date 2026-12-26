package com.bililitetv.ui

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bililitetv.R
import com.bililitetv.util.DownloadProgress
import com.bililitetv.util.ReleaseInfo
import com.bililitetv.util.UpdateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Apple tvOS-styled in-app update dialog with live progress bar, speed readout,
 * active route/mirror badge, and cooperative download cancellation.
 */
object UpdateProgressDialog {

    private fun dp(activity: AppCompatActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun formatMb(bytes: Long): String =
        if (bytes <= 0L) "--" else String.format("%.1f MB", bytes / (1024.0 * 1024.0))

    fun show(activity: AppCompatActivity, release: ReleaseInfo) {
        if (activity.isFinishing || activity.isDestroyed) return

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(activity, 24), dp(activity, 22), dp(activity, 24), dp(activity, 22))
            minimumWidth = dp(activity, 500)
        }

        // Header row: title + route badge
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(activity).apply {
            text = "发现新版本 v${release.versionName}"
            textSize = 18f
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

        val routeBadge = TextView(activity).apply {
            text = "待下载"
            textSize = 11.5f
            setTextColor(Color.parseColor("#E5E5EA"))
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#26FFFFFF"))
                cornerRadius = dp(activity, 99).toFloat()
            }
        }
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(routeBadge)
        root.addView(headerRow)

        // Changelog box
        val notesTv = TextView(activity).apply {
            text = release.notes.ifBlank { "常规改进与问题修复" }
            textSize = 13f
            setLineSpacing(4f, 1f)
            setTextColor(Color.parseColor("#D1D1D6"))
            setBackgroundResource(R.drawable.comment_sub_box_bg)
            setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12))
            maxLines = 6
        }
        root.addView(
            notesTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 14)
            }
        )

        // Progress block
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusTv = TextView(activity).apply {
            text = "支持 30s 连接 / 120s 读取超时与多镜像自动回退"
            textSize = 12.5f
            setTextColor(Color.parseColor("#D1D1D6"))
        }
        val percentTv = TextView(activity).apply {
            text = "0%"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
        statusRow.addView(statusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(percentTv)
        root.addView(
            statusRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 16)
            }
        )

        val trackBg = GradientDrawable().apply {
            setColor(Color.parseColor("#22FFFFFF"))
            cornerRadius = dp(activity, 4).toFloat()
        }
        val fillFg = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(activity, 4).toFloat()
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressDrawable = LayerDrawable(
                arrayOf(trackBg, ClipDrawable(fillFg, Gravity.START, ClipDrawable.HORIZONTAL))
            ).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
        }
        root.addView(
            progressBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 8)).apply {
                topMargin = dp(activity, 8)
            }
        )

        val statsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bytesTv = TextView(activity).apply {
            text = if (release.assetSizeBytes > 0L) "0.0 MB / ${formatMb(release.assetSizeBytes)}" else "准备就绪"
            textSize = 11.5f
            setTextColor(Color.parseColor("#8E8E93"))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val speedTv = TextView(activity).apply {
            text = "-- MB/s"
            textSize = 11.5f
            setTextColor(Color.parseColor("#8E8E93"))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        statsRow.addView(bytesTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statsRow.addView(speedTv)
        root.addView(
            statsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 6)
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
        val btnCancel = Button(activity).apply {
            text = "稍后再说"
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
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 42)))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(activity, 18)
            }
        )

        var downloadJob: Job? = null
        dialog.setOnDismissListener { downloadJob?.cancel() }

        fun applyProgress(p: DownloadProgress) {
            if (!dialog.isShowing) return
            progressBar.progress = p.percent.coerceIn(0, 100)
            percentTv.text = "${p.percent}%"
            statusTv.text = p.statusMessage
            routeBadge.text = p.routeLabel
            if (p.routeLabel.contains("镜像") || p.routeLabel == "校验通过") {
                routeBadge.setTextColor(Color.parseColor("#30D158"))
                (routeBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#2A30D158"))
            }
            if (p.totalBytes > 0L) {
                bytesTv.text = "${formatMb(p.downloadedBytes)} / ${formatMb(p.totalBytes)}"
            } else if (p.downloadedBytes > 0L) {
                bytesTv.text = formatMb(p.downloadedBytes)
            }
            speedTv.text = if (p.speedBytesPerSec > 0L) {
                String.format("%.1f MB/s", p.speedBytesPerSec / (1024.0 * 1024.0))
            } else if (p.percent >= 100) {
                "校验完成"
            } else {
                "连接中…"
            }
        }

        btnPrimary.setOnClickListener {
            if (downloadJob?.isActive == true) return@setOnClickListener
            btnPrimary.isEnabled = false
            btnPrimary.text = "下载中…"
            btnCancel.text = "取消下载"
            downloadJob = activity.lifecycleScope.launch {
                try {
                    val res = UpdateManager.downloadAndInstall(activity, release) { p ->
                        applyProgress(p)
                    }
                    if (!dialog.isShowing) return@launch
                    res.onSuccess {
                        dialog.dismiss()
                    }.onFailure { err ->
                        btnPrimary.isEnabled = true
                        btnPrimary.text = "重试下载"
                        btnCancel.text = "关闭"
                        statusTv.text = err.message ?: "下载失败"
                        routeBadge.text = "下载失败"
                        routeBadge.setTextColor(Color.parseColor("#FF453A"))
                        TvToast.show(activity, err.message ?: "更新下载失败", 3200L)
                    }
                } catch (_: CancellationException) {
                    // User cancelled
                }
            }
        }

        btnCancel.setOnClickListener {
            downloadJob?.cancel()
            dialog.dismiss()
        }

        dialog.setContentView(root)
        runCatching { dialog.show() }
        btnPrimary.requestFocus()
    }
}
