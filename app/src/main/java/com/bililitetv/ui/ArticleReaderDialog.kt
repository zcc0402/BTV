package com.bililitetv.ui

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil.load
import com.bililitetv.BiliApp
import com.bililitetv.R
import com.bililitetv.model.ArticleDetail
import com.bililitetv.model.CommentImage
import com.bililitetv.model.CommentLink
import com.bililitetv.model.CommentLinkType
import com.bililitetv.network.BiliApi
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

/**
 * Apple Books / Safari Reader Mode for 4K OLED TV sofa reading (v5.10.0):
 * - Ergonomic 520dp default narrow reading column (~54% of 960dp TV viewport, ~16-18 deg viewing angle)
 *   with persisted 3-step width presets (480dp / 520dp / 620dp) and 3-step font sizes (18/21/24sp)
 * - MENU or DPAD_LEFT anywhere jumps straight to top control bar
 * - DPAD_RIGHT focuses inline images directly + top bar image gallery pill with exact startIndex
 */
object ArticleReaderDialog {

    private val fontSizes = floatArrayOf(18f, 21f, 24f)
    private val widthPresetsDp = intArrayOf(480, 520, 620)
    private val widthLabels = arrayOf("窄栏", "适中", "宽栏")

    private fun dp(activity: AppCompatActivity, v: Int): Int =
        (v * activity.resources.displayMetrics.density).toInt()

    private fun resolveColWidthPx(activity: AppCompatActivity, widthIdx: Int): Int {
        val screenW = activity.resources.displayMetrics.widthPixels
        val maxW = (screenW - dp(activity, 64)).coerceAtLeast(dp(activity, 360))
        val target = dp(activity, widthPresetsDp[widthIdx.coerceIn(0, widthPresetsDp.lastIndex)])
        return target.coerceAtMost(maxW)
    }

    fun show(
        activity: AppCompatActivity,
        biliApi: BiliApi,
        link: CommentLink
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val authStorage = BiliApp.authStorage
        var fontIdx = authStorage.readerFontIndex
        var widthIdx = authStorage.readerWidthIndex

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#F508080A")))
            window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#08080A"))
            setPadding(dp(activity, 32), dp(activity, 18), dp(activity, 32), dp(activity, 18))
        }

        val colWidthPx = resolveColWidthPx(activity, widthIdx)

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 12))
        }
        val progressTv = TextView(activity).apply {
            text = "正在加载…"
            textSize = 13f
            setTextColor(Color.parseColor("#8E8E93"))
        }
        topBar.addView(progressTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val bodyTextViews = mutableListOf<TextView>()
        val headingTextViews = mutableListOf<TextView>()
        val quoteTextViews = mutableListOf<TextView>()
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = true
            isFocusable = true
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(activity, 34), dp(activity, 26), dp(activity, 34), dp(activity, 34))
        }
        val paper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(paper, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fun applyWidthPreset() {
            val w = resolveColWidthPx(activity, widthIdx)
            (topBar.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = w
                topBar.layoutParams = it
            }
            (scroll.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = w
                scroll.layoutParams = it
            }
        }

        val btnFont = makePill(activity, "字号 ${fontSizes[fontIdx].toInt()}sp") { btn ->
            fontIdx = (fontIdx + 1) % fontSizes.size
            authStorage.readerFontIndex = fontIdx
            val sz = fontSizes[fontIdx]
            btn.text = "字号 ${sz.toInt()}sp"
            bodyTextViews.forEach { it.textSize = sz }
            headingTextViews.forEach { it.textSize = sz + 1.5f }
            quoteTextViews.forEach { it.textSize = (sz - 1f).coerceAtLeast(16f) }
        }
        topBar.addView(btnFont, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 34)).apply {
            marginEnd = dp(activity, 8)
        })

        val btnWidth = makePill(activity, widthLabels[widthIdx]) { btn ->
            widthIdx = (widthIdx + 1) % widthPresetsDp.size
            authStorage.readerWidthIndex = widthIdx
            btn.text = widthLabels[widthIdx]
            applyWidthPreset()
        }
        topBar.addView(btnWidth, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 34)).apply {
            marginEnd = dp(activity, 8)
        })

        var allImages: List<CommentImage> = emptyList()
        val inlineImageViews = mutableListOf<ImageView>()
        val btnGallery = makePill(activity, "配图") {
            if (allImages.isNotEmpty()) {
                ImagePreviewDialog.show(activity, allImages, 0)
            }
        }.apply { visibility = View.GONE }
        topBar.addView(btnGallery, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 34)).apply {
            marginEnd = dp(activity, 8)
        })

        var loadedDetail: ArticleDetail? = null
        val btnAuthor = makePill(activity, "作者") {
            val mid = loadedDetail?.authorMid ?: 0L
            if (mid > 0L) {
                dialog.dismiss()
                activity.startActivity(
                    Intent(activity, SpaceActivity::class.java).apply {
                        putExtra(SpaceActivity.EXTRA_MID, mid)
                        putExtra(SpaceActivity.EXTRA_NAME, loadedDetail?.author.orEmpty())
                    }
                )
            } else {
                TvToast.show(activity, "暂无作者主页信息")
            }
        }.apply { visibility = View.GONE }
        topBar.addView(btnAuthor, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 34)).apply {
            marginEnd = dp(activity, 8)
        })

        var qrJob: kotlinx.coroutines.Job? = null
        val btnQr = makePill(activity, "扫码") {
            val qrUrl = loadedDetail?.sourceUrl?.ifBlank { link.url } ?: link.url.ifBlank { link.target }
            qrJob?.cancel()
            qrJob = activity.lifecycleScope.launch {
                val qrBmp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { renderQr(qrUrl, 300) }
                if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                    TvDarkModal.showQrPrompt(
                        context = activity,
                        title = loadedDetail?.title ?: link.label,
                        subtitle = "手机扫码继续阅读：\n\n$qrUrl",
                        qrBitmap = qrBmp
                    )
                }
            }
        }
        topBar.addView(btnQr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(activity, 34)))

        val topButtons = listOf(btnFont, btnWidth, btnGallery, btnAuthor, btnQr)

        root.addView(topBar, LinearLayout.LayoutParams(colWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(colWidthPx, 0, 1f))

        fun updateProgressLabel() {
            val child = scroll.getChildAt(0) ?: return
            val maxScroll = (child.height - scroll.height).coerceAtLeast(1)
            val pct = ((scroll.scrollY * 100f) / maxScroll).toInt().coerceIn(0, 100)
            val meta = loadedDetail?.let { "${it.author} · ${it.publishTime}" }.orEmpty()
            progressTv.text = if (meta.isNotBlank()) "$meta · $pct%" else "$pct%"
        }

        val scrollListener = android.view.ViewTreeObserver.OnScrollChangedListener { updateProgressLabel() }
        scroll.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        var loadJob: kotlinx.coroutines.Job? = null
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
            if (scroll.viewTreeObserver.isAlive) {
                scroll.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
            }
        }

        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            val focused = dialog.currentFocus
            val inTopBar = focused in topButtons
            when (keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (inTopBar) scroll.requestFocus() else btnFont.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (inTopBar) {
                        val visibleBtns = topButtons.filter { it.visibility == View.VISIBLE }
                        val idx = visibleBtns.indexOf(focused)
                        return@setOnKeyListener idx <= 0
                    }
                    // Jump straight to top bar from anywhere in the article
                    btnFont.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (inTopBar) {
                        val visibleBtns = topButtons.filter { it.visibility == View.VISIBLE }
                        val idx = visibleBtns.indexOf(focused)
                        return@setOnKeyListener idx < 0 || idx >= visibleBtns.lastIndex
                    }
                    if (inlineImageViews.isNotEmpty()) {
                        val curIdx = inlineImageViews.indexOf(focused)
                        val target = if (curIdx >= 0) {
                            inlineImageViews[(curIdx + 1) % inlineImageViews.size]
                        } else {
                            // Focus first image near or below current scrollY
                            inlineImageViews.firstOrNull { it.bottom >= scroll.scrollY } ?: inlineImageViews.first()
                        }
                        target.requestFocus()
                        scroll.smoothScrollTo(0, (target.top - dp(activity, 36)).coerceAtLeast(0))
                        return@setOnKeyListener true
                    }
                    false
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (inTopBar) {
                        scroll.requestFocus()
                        return@setOnKeyListener true
                    }
                    if (focused is ImageView) scroll.requestFocus()
                    val step = (scroll.height * 0.45f).toInt().coerceAtLeast(dp(activity, 180))
                    scroll.smoothScrollBy(0, step)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (inTopBar) return@setOnKeyListener true
                    if (focused is ImageView) scroll.requestFocus()
                    if (scroll.scrollY <= 8) {
                        btnFont.requestFocus()
                        return@setOnKeyListener true
                    }
                    val step = (scroll.height * 0.45f).toInt().coerceAtLeast(dp(activity, 180))
                    scroll.smoothScrollBy(0, -step)
                    true
                }
                else -> false
            }
        }

        val loadingTv = TextView(activity).apply {
            text = "正在排版正文…"
            textSize = 18f
            setTextColor(Color.parseColor("#8E8E93"))
            setPadding(0, dp(activity, 40), 0, dp(activity, 40))
        }
        paper.addView(loadingTv)

        dialog.setContentView(root)
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown) {
            activity.lifecycle.removeObserver(lifecycleObserver)
            if (scroll.viewTreeObserver.isAlive) {
                scroll.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
            }
            return
        }
        TvToast.setOverlayWindow(dialog.window)
        scroll.requestFocus()

        loadJob = activity.lifecycleScope.launch {
            val detail = try {
                when (link.type) {
                    CommentLinkType.DYNAMIC -> biliApi.fetchDynamicDetail(link.target)
                    CommentLinkType.ARTICLE -> biliApi.fetchArticleDetail(link.target)
                    else -> null
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (!dialog.isShowing || activity.isFinishing || activity.isDestroyed) return@launch
            paper.removeAllViews()
            bodyTextViews.clear()
            headingTextViews.clear()
            quoteTextViews.clear()
            inlineImageViews.clear()

            if (detail == null || detail.blocks.isEmpty()) {
                progressTv.text = link.label
                val emptyTv = TextView(activity).apply {
                    text = "该页面暂不支持直接解析全文，可点击右上角「扫码」在手机端查看。"
                    textSize = fontSizes[fontIdx]
                    setLineSpacing(8f, 1.5f)
                    setTextColor(Color.parseColor("#E5E5EA"))
                }
                paper.addView(emptyTv)
                btnQr.requestFocus()
                return@launch
            }

            loadedDetail = detail
            if (detail.authorMid > 0L) btnAuthor.visibility = View.VISIBLE

            val titleTv = TextView(activity).apply {
                text = detail.title
                textSize = 23f
                setTypeface(null, Typeface.BOLD)
                setLineSpacing(4f, 1.25f)
                setTextColor(Color.WHITE)
            }
            paper.addView(titleTv)

            val metaTv = TextView(activity).apply {
                text = listOf(detail.author, detail.publishTime).filter { it.isNotBlank() }.joinToString("  ·  ")
                textSize = 13f
                setTextColor(Color.parseColor("#8E8E93"))
                setPadding(0, dp(activity, 8), 0, dp(activity, 20))
            }
            paper.addView(metaTv)

            allImages = detail.blocks.filter { it.isImage && it.imageUrl.isNotBlank() }
                .map { CommentImage(it.imageUrl) }
            if (allImages.isNotEmpty()) {
                btnGallery.text = "配图 (${allImages.size})"
                btnGallery.visibility = View.VISIBLE
            }

            var imgCounter = 0
            detail.blocks.forEach { block ->
                if (block.isImage && block.imageUrl.isNotBlank()) {
                    val myIndex = imgCounter++
                    val img = ImageView(activity).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        isFocusable = true
                        setBackgroundResource(R.drawable.card_focus_bg)
                        setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4))
                        load(com.bililitetv.util.ImageUrlOptimizer.forReaderImage(block.imageUrl)) {
                            size(1280, 1280)
                            crossfade(true)
                        }
                        setOnClickListener {
                            ImagePreviewDialog.show(
                                activity,
                                allImages.ifEmpty { listOf(CommentImage(block.imageUrl)) },
                                startIndex = myIndex
                            )
                        }
                    }
                    inlineImageViews.add(img)
                    paper.addView(
                        img,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(activity, 10)
                            bottomMargin = dp(activity, 18)
                        }
                    )
                } else if (block.text.isNotBlank()) {
                    val tv = TextView(activity).apply {
                        text = block.text
                        if (block.isHeading) {
                            textSize = (fontSizes[fontIdx] + 1.5f)
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(Color.WHITE)
                            setLineSpacing(4f, 1.35f)
                            setPadding(0, dp(activity, 10), 0, dp(activity, 4))
                            headingTextViews.add(this)
                        } else if (block.isQuote) {
                            textSize = (fontSizes[fontIdx] - 1f).coerceAtLeast(16f)
                            setTextColor(Color.parseColor("#AEAEB2"))
                            setLineSpacing(6f, 1.52f)
                            setBackgroundColor(Color.parseColor("#1C1C1E"))
                            setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10))
                            quoteTextViews.add(this)
                        } else {
                            textSize = fontSizes[fontIdx]
                            setLineSpacing(6f, 1.58f)
                            setTextColor(Color.parseColor("#E5E5EA"))
                            bodyTextViews.add(this)
                        }
                    }
                    paper.addView(
                        tv,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(activity, 16)
                        }
                    )
                }
            }
            scroll.post {
                if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    updateProgressLabel()
                }
            }
        }
    }

    private fun makePill(activity: AppCompatActivity, label: String, onClick: (Button) -> Unit): Button =
        Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 12.5f
            setTextColor(ContextCompat.getColorStateList(activity, R.color.pill_text_color))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(activity, 12), 0, dp(activity, 12), 0)
            isFocusable = true
            setOnClickListener { onClick(this) }
        }

    private fun renderQr(content: String, sizePx: Int): Bitmap? = runCatching {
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
