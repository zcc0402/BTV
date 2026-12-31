package com.bililitetv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import coil.dispose
import coil.imageLoader
import coil.load
import coil.request.ImageRequest
import coil.size.Precision
import com.bililitetv.R
import com.bililitetv.model.CommentImage

/**
 * Full-screen Android TV image & long-image previewer.
 * - Pure OLED dark backdrop (#F2000000), unobstructed full-screen viewing with auto-hiding
 *   bottom status pill (fades out after 2s so it never blocks the image).
 */
object ImagePreviewDialog {

    fun show(context: Context, images: List<CommentImage>, startIndex: Int = 0) {
        if (images.isEmpty()) return
        val hostAct = context as? android.app.Activity
        if (hostAct != null && (hostAct.isFinishing || hostAct.isDestroyed)) return
        var currentIndex = startIndex.coerceIn(0, images.lastIndex)
        var isLongOrZoomed = false
        var loadFailed = false

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#F2000000")))

        val root = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val scrollView = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFillViewport = true
            isVerticalScrollBarEnabled = true
        }

        val imageView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        scrollView.addView(imageView)
        root.addView(scrollView)

        val progressBar = ProgressBar(context).apply {
            indeterminateDrawable = context.getDrawable(R.drawable.tv_spinner_ring)
            layoutParams = FrameLayout.LayoutParams(
                (38 * context.resources.displayMetrics.density).toInt(),
                (38 * context.resources.displayMetrics.density).toInt(),
                Gravity.CENTER
            )
        }
        root.addView(progressBar)

        val density = context.resources.displayMetrics.density
        val hud = TextView(context).apply {
            setBackgroundResource(R.drawable.toast_pill_bg)
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding((18 * density).toInt(), (8 * density).toInt(), (18 * density).toInt(), (8 * density).toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = (20 * density).toInt() }
            visibility = View.GONE
        }
        root.addView(hud)

        val hideHudRunnable = Runnable {
            hud.animate().cancel()
            hud.animate()
                .alpha(0f)
                .setDuration(220L)
                .withEndAction { hud.visibility = View.GONE }
                .start()
        }

        fun showHudBriefly(text: String, autoHide: Boolean = true) {
            hud.removeCallbacks(hideHudRunnable)
            hud.animate().cancel()
            hud.text = text
            hud.visibility = View.VISIBLE
            hud.alpha = 0.9f
            if (autoHide) {
                hud.postDelayed(hideHudRunnable, 1800L)
            }
        }

        fun applyDisplayMode() {
            val lp = imageView.layoutParams as FrameLayout.LayoutParams
            if (isLongOrZoomed) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                imageView.adjustViewBounds = true
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
            } else {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.CENTER
                imageView.adjustViewBounds = false
                imageView.scaleType = ImageView.ScaleType.FIT_CENTER
            }
            imageView.layoutParams = lp
            scrollView.scrollTo(0, 0)
            val pagePrefix = if (images.size > 1) "${currentIndex + 1} / ${images.size} · " else ""
            val modeTag = if (isLongOrZoomed) "放大滚动 · 确定键适应全屏" else "确定键放大"
            showHudBriefly("$pagePrefix$modeTag")
        }

        fun prefetchNext(idx: Int) {
            if (images.size <= 1) return
            val nextImg = images[(idx + 1) % images.size]
            val req = ImageRequest.Builder(context)
                .data(nextImg.url)
                .size(1920, 3840)
                .precision(Precision.INEXACT)
                .build()
            context.imageLoader.enqueue(req)
        }

        fun loadCurrent() {
            val reqIdx = currentIndex
            val img = images[reqIdx]
            loadFailed = false
            isLongOrZoomed = img.width > 0 && img.height > (img.width * 3.5)
            applyDisplayMode()
            progressBar.visibility = View.VISIBLE
            imageView.load(img.url) {
                crossfade(true)
                size(1920, 3840)
                precision(Precision.INEXACT)
                listener(
                    onSuccess = { _, result ->
                        if (!dialog.isShowing || reqIdx != currentIndex ||
                            (hostAct != null && (hostAct.isFinishing || hostAct.isDestroyed))
                        ) return@listener
                        loadFailed = false
                        progressBar.visibility = View.GONE
                        val d = result.drawable
                        if (img.width <= 0 && d.intrinsicWidth > 0 && d.intrinsicHeight > d.intrinsicWidth * 3.5) {
                            isLongOrZoomed = true
                            applyDisplayMode()
                        }
                        prefetchNext(currentIndex)
                    },
                    onError = { _, _ ->
                        if (!dialog.isShowing || reqIdx != currentIndex ||
                            (hostAct != null && (hostAct.isFinishing || hostAct.isDestroyed))
                        ) return@listener
                        loadFailed = true
                        progressBar.visibility = View.GONE
                        showHudBriefly("图片加载失败 (${currentIndex + 1}/${images.size}) · 按确定键重试", autoHide = false)
                    }
                )
            }
        }

        // Dismiss cleanup is registered once below alongside TvToast.clearOverlayWindow.

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (images.size > 1) {
                        currentIndex = (currentIndex + 1) % images.size
                        loadCurrent()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (images.size > 1) {
                        currentIndex = if (currentIndex == 0) images.lastIndex else currentIndex - 1
                        loadCurrent()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.repeatCount > 0) scrollView.scrollBy(0, 320) else scrollView.smoothScrollBy(0, 260)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.repeatCount > 0) scrollView.scrollBy(0, -320) else scrollView.smoothScrollBy(0, -260)
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (loadFailed) {
                        loadCurrent()
                    } else {
                        isLongOrZoomed = !isLongOrZoomed
                        applyDisplayMode()
                    }
                    true
                }
                else -> false
            }
        }

        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val owner = context as? LifecycleOwner
        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
        }
        owner?.lifecycle?.addObserver(lifecycleObserver)
        dialog.setOnDismissListener {
            owner?.lifecycle?.removeObserver(lifecycleObserver)
            hud.removeCallbacks(hideHudRunnable)
            hud.animate().cancel()
            imageView.dispose()
            imageView.setImageDrawable(null)
            TvToast.clearOverlayWindow(dialog.window)
        }
        val act = context as? android.app.Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) {
            owner?.lifecycle?.removeObserver(lifecycleObserver)
            return
        }
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown) {
            owner?.lifecycle?.removeObserver(lifecycleObserver)
            return
        }
        TvToast.setOverlayWindow(dialog.window)
        loadCurrent()
    }
}
