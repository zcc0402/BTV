package com.bililitetv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Choreographer
import android.view.View
import com.bililitetv.model.DanmakuItem
import kotlin.math.ceil

/**
 * High-performance VSYNC-locked Android TV danmaku renderer:
 * - Choreographer frameTimeNanos VSYNC loop (eliminates delay(16L) beat judder on 60/120Hz TVs)
 * - Per-item pre-rendered Bitmap cache (stroke + fill rendered once on spawn, <1ms blit per frame on 4K TV)
 * - Paint-level alpha (keeps View.alpha = 1f to avoid 33MB 4K offscreen FBO layer)
 * - O(log N) seek lookup, O(N + R) row collision check, zero idle redraws, and live FPS telemetry.
 */
class DanmakuOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val MAX_SPAWN_PER_TICK = 4
        internal const val MAX_POOLED_BITMAPS = 48
        private const val WIDTH_BUCKET_PX = 64
        private const val HEIGHT_BUCKET_PX = 16
        private const val MAX_REUSE_WIDTH_SLACK_PX = WIDTH_BUCKET_PX * 2
        private const val MAX_REUSE_HEIGHT_SLACK_PX = HEIGHT_BUCKET_PX
        internal fun selectReusableBitmapIndex(
            poolDims: List<Pair<Int, Int>>,
            requiredW: Int,
            requiredH: Int
        ): Int {
            if (requiredW <= 0 || requiredH <= 0) return -1
            var bestIdx = -1
            var bestArea = Int.MAX_VALUE
            val maxW = requiredW + MAX_REUSE_WIDTH_SLACK_PX
            val maxH = requiredH + MAX_REUSE_HEIGHT_SLACK_PX
            for (i in 0 until poolDims.size) {
                val (w, h) = poolDims[i]
                if (w in requiredW..maxW && h in requiredH..maxH) {
                    if (w == requiredW && h == requiredH) return i
                    val area = w * h
                    if (area < bestArea) {
                        bestArea = area
                        bestIdx = i
                    }
                }
            }
            return bestIdx
        }
        
        internal fun bucketBitmapDim(px: Int, step: Int, maxDim: Int): Int {
            val clamped = px.coerceIn(1, maxDim)
            val rounded = ((clamped + step - 1) / step) * step
            return rounded.coerceAtMost(maxDim)
        }

        internal fun canFitScrollTail(
            tailX: Float,
            prevSpeedPxPerSec: Float,
            viewWidth: Float,
            newSpeedPxPerSec: Float
        ): Boolean {
            if (tailX < 0f) return true
            if (tailX >= viewWidth) return false
            if (newSpeedPxPerSec > prevSpeedPxPerSec) {
                val distPx = (viewWidth - tailX).coerceAtLeast(0f)
                val catchUpSec = distPx / (newSpeedPxPerSec - prevSpeedPxPerSec)
                val prevExitSec = (tailX - 28f).coerceAtLeast(0f) / prevSpeedPxPerSec.coerceAtLeast(1f)
                if (catchUpSec < prevExitSec) return false
            }
            return true
        }
    }

    private data class ActiveDanmaku(
        val item: DanmakuItem,
        val row: Int,
        var textWidth: Float,
        var x: Float,
        val speedPxPerSec: Float,
        var remainingSec: Float,
        var bitmap: Bitmap?,
        var padPx: Float,
        var baselineOffsetY: Float
    )

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.BLACK
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val offscreenCanvas = Canvas()
    private val bitmapPool = ArrayDeque<Bitmap>(MAX_POOLED_BITMAPS)
    private var cachedDrawStroke = true
    private var cachedPad = 5
    private var cachedTextHeight = 1f
    private var cachedBaseline = 1f
    private var cachedLineHeight = 1f
    private var cachedTopMargin = 1f
    private val textWidthCache = android.util.LruCache<String, Float>(128)

    init {
        refreshTextMetrics()
    }

    private fun refreshTextMetrics() {
        cachedDrawStroke = strokePaint.strokeWidth >= 1.2f
        cachedPad = if (cachedDrawStroke) ceil(strokePaint.strokeWidth).toInt() + 2 else 2
        val fm = textPaint.fontMetrics
        cachedTextHeight = (fm.descent - fm.ascent).coerceAtLeast(1f)
        cachedBaseline = cachedPad - fm.ascent
        cachedLineHeight = textPaint.textSize * if (lineSpacingFactor > 0f) lineSpacingFactor else 1.32f
        cachedTopMargin = textPaint.textSize + 12f
    }

    private fun measureTextCached(text: String): Float {
        val cached = textWidthCache.get(text)
        if (cached != null) return cached
        val measured = textPaint.measureText(text)
        textWidthCache.put(text, measured)
        return measured
    }

    private var allItems: List<DanmakuItem> = emptyList()
    private val active = mutableListOf<ActiveDanmaku>()
    private var nextIndex = 0
    private var lastPositionSec = 0.0

    // Choreographer VSYNC loop state
    private var choreographer: Choreographer? = null
    private var vsyncRunning = false
    private var isPlayingState = false
    private var lastFrameNanos = 0L

    // Live FPS telemetry (updated every ~500ms)
    private var fpsWindowStartNanos = 0L
    private var fpsFrameCount = 0
    @Volatile
    var currentFps: Int = 0
        private set

    val activeCount: Int
        get() = active.size

    // Reusable collision buffers to avoid per-frame allocations
    private var scrollRowBusy = BooleanArray(32)
    private var topRowBusy = BooleanArray(32)
    private var bottomRowBusy = BooleanArray(32)
    private var scrollRowRightmostTailX = FloatArray(0)
    private var scrollRowRightmostSpeed = FloatArray(0)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!vsyncRunning) return
            if (!isAttachedToWindow || !isDanmakuVisible || !isPlayingState || active.isEmpty()) {
                stopVsync()
                return
            }

            if (lastFrameNanos == 0L) {
                lastFrameNanos = frameTimeNanos
            }
            val dtSec = ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
            lastFrameNanos = frameTimeNanos

            // Update FPS counter over 500ms sliding window
            if (fpsWindowStartNanos == 0L) {
                fpsWindowStartNanos = frameTimeNanos
                fpsFrameCount = 0
            }
            fpsFrameCount++
            val elapsedNanos = frameTimeNanos - fpsWindowStartNanos
            if (elapsedNanos >= 500_000_000L) {
                currentFps = ((fpsFrameCount * 1_000_000_000.0) / elapsedNanos).toInt().coerceIn(0, 240)
                fpsWindowStartNanos = frameTimeNanos
                fpsFrameCount = 0
            }

            val clampedPlaybackSpeed = playbackSpeed.coerceIn(0.5f, 4.0f)
            var i = active.size - 1
            while (i >= 0) {
                val d = active[i]
                if (d.item.mode == 4 || d.item.mode == 5) {
                    d.remainingSec -= dtSec * clampedPlaybackSpeed
                    if (d.remainingSec <= 0f) {
                        recycleDanmakuBitmap(d)
                        active.removeAt(i)
                    }
                } else {
                    d.x -= d.speedPxPerSec * dtSec * clampedPlaybackSpeed
                    if (d.x + d.textWidth < 0f) {
                        recycleDanmakuBitmap(d)
                        active.removeAt(i)
                    }
                }
i--                
            }

            invalidate()
            if (active.isNotEmpty() && isPlayingState && isDanmakuVisible) {
                choreographer?.postFrameCallback(this)
            } else {
                stopVsync()
            }
        }
    }

    var isDanmakuVisible: Boolean = true
        set(value) {
            field = value
            if (!value) {
                clearActive()
                stopVsync()
            } else if (isPlayingState && active.isNotEmpty()) {
                startVsyncIfNeeded()
            }
            invalidate()
        }

    var areaRatio: Float = 0.5f
    var playbackSpeed: Float = 1.0f
    private var speedFactor: Float = 1.0f
    private var maxOnScreen: Int = 45
    private var lineSpacingFactor: Float = 1.32f
    private var blockTop: Boolean = false
    private var blockBottom: Boolean = false
    private var blockScroll: Boolean = false

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        choreographer = Choreographer.getInstance()
        if (isDanmakuVisible && isPlayingState && active.isNotEmpty()) {
            startVsyncIfNeeded()
        }
    }

    override fun onDetachedFromWindow() {
        stopVsync()
        clearActive()
        clearBitmapPool()
        choreographer = null
        super.onDetachedFromWindow()
    }

    private fun startVsyncIfNeeded() {
        if (vsyncRunning || !isAttachedToWindow || !isDanmakuVisible || !isPlayingState || active.isEmpty()) return
        val ch = choreographer ?: Choreographer.getInstance().also { choreographer = it }
        vsyncRunning = true
        lastFrameNanos = 0L
        ch.postFrameCallback(frameCallback)
    }

    private fun stopVsync() {
        if (vsyncRunning) {
            choreographer?.removeFrameCallback(frameCallback)
            vsyncRunning = false
        }
        lastFrameNanos = 0L
        fpsWindowStartNanos = 0L
        fpsFrameCount = 0
        if (!isPlayingState || !isDanmakuVisible) {
            currentFps = 0
        }
    }

    private fun clearBitmapPool() {
        while (bitmapPool.isNotEmpty()) {
            val bmp = bitmapPool.removeFirst()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun acquireBitmap(bw: Int, bh: Int): Bitmap {
        var bestIdx = -1
        var bestArea = Int.MAX_VALUE
        val maxW = bw + MAX_REUSE_WIDTH_SLACK_PX
        val maxH = bh + MAX_REUSE_HEIGHT_SLACK_PX
        var i = 0
        while (i < bitmapPool.size) {
            val cand = bitmapPool[i]
            if (cand.isRecycled || !cand.isMutable) {
                bitmapPool.removeAt(i)
                continue
            }
            val w = cand.width
            val h = cand.height
            if (w == bw && h == bh) {
                bestIdx = i
                break
            }
            if (w in bw..maxW && h in bh..maxH) {
                val area = w * h
                if (area < bestArea) {
                    bestArea = area
                    bestIdx = i
                }
            }
            i++
        }
        if (bestIdx >= 0) {
            val reused = bitmapPool.removeAt(bestIdx)
            reused.eraseColor(Color.TRANSPARENT)
            return reused
        }
        return Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    }

    private fun recycleDanmakuBitmap(d: ActiveDanmaku) {
        val bmp = d.bitmap
        d.bitmap = null
        if (bmp == null || bmp.isRecycled) return
        if (bmp.isMutable && bmp.width <= 1920 && bmp.height <= 256 && bitmapPool.size < MAX_POOLED_BITMAPS) {
            bitmapPool.addLast(bmp)
        } else {
            bmp.recycle()
        }
    }

    private fun clearActive() {
        for (i in 0 until active.size) {
            recycleDanmakuBitmap(active[i])
        }
        active.clear()
    }

    private fun renderDanmakuBitmap(text: String, color: Int, textWidth: Float): Bitmap? {
        val pad = cachedPad
        val bw = bucketBitmapDim(ceil(textWidth).toInt() + pad * 2, WIDTH_BUCKET_PX, 3840)
        val bh = bucketBitmapDim(ceil(cachedTextHeight).toInt() + pad * 2, HEIGHT_BUCKET_PX, 512)
        return try {
            val bmp = acquireBitmap(bw, bh)
            offscreenCanvas.setBitmap(bmp)
            if (cachedDrawStroke) {
                offscreenCanvas.drawText(text, pad.toFloat(), cachedBaseline, strokePaint)
            }
            textPaint.color = color
            offscreenCanvas.drawText(text, pad.toFloat(), cachedBaseline, textPaint)
            offscreenCanvas.setBitmap(null)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    fun configureStyle(
        sizeSp: Float,
        alphaRatio: Float,
        displayAreaRatio: Float,
        speedFactor: Float = this.speedFactor,
        maxOnScreen: Int = this.maxOnScreen,
        strokeWidthPx: Float = strokePaint.strokeWidth,
        bold: Boolean = true,
        lineSpacing: Float = this.lineSpacingFactor,
        blockTop: Boolean = this.blockTop,
        blockBottom: Boolean = this.blockBottom,
        blockScroll: Boolean = this.blockScroll
    ) {
        val px = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            sizeSp,
            resources.displayMetrics
        )
        val tf = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (textPaint.typeface != tf || textPaint.textSize != px) {
            textWidthCache.evictAll()
        }
        textPaint.typeface = tf
        strokePaint.typeface = tf
        textPaint.textSize = px
        strokePaint.textSize = px
        strokePaint.strokeWidth = strokeWidthPx.coerceIn(1f, 8f)
        refreshTextMetrics()

        // Keep View.alpha = 1f to avoid full-screen 4K offscreen FBO allocation; apply alpha on Paint instead
        val clampedAlpha = alphaRatio.coerceIn(0.2f, 1.0f)
        if (this.alpha != 1.0f) this.alpha = 1.0f
        bitmapPaint.alpha = (clampedAlpha * 255f).toInt().coerceIn(51, 255)
        textPaint.alpha = 255
        strokePaint.alpha = 255

        areaRatio = displayAreaRatio.coerceIn(0.25f, 1.0f)
        this.speedFactor = speedFactor.coerceIn(0.5f, 2.0f)
        this.maxOnScreen = maxOnScreen.coerceIn(10, 100)
        this.lineSpacingFactor = lineSpacing.coerceIn(1.05f, 1.8f)
        refreshTextMetrics()
        this.blockTop = blockTop
        this.blockBottom = blockBottom
        this.blockScroll = blockScroll

        // Re-render active bitmaps to reflect updated size/stroke/bold and drop blocked modes
        var i = active.size - 1
        while (i >= 0) {
            val d = active[i]
            if (isModeBlocked(d.item.mode)) {
                recycleDanmakuBitmap(d)
                active.removeAt(i)
            } else {
                recycleDanmakuBitmap(d)
                val tw = measureTextCached(d.item.text)
                val bmp = renderDanmakuBitmap(d.item.text, d.item.color, tw)
                d.textWidth = tw
                if ((d.item.mode == 4 || d.item.mode == 5) && width > 0) {
                    d.x = (width - tw) / 2f
                }
                d.padPx = cachedPad.toFloat()
                d.baselineOffsetY = cachedBaseline
                d.bitmap = bmp
            }
            i--
        }
        invalidate()
    }

    private fun isModeBlocked(mode: Int): Boolean = when (mode) {
        5 -> blockTop
        4 -> blockBottom
        else -> blockScroll
    }

    private fun findFirstIndexAtOrAfter(positionSec: Double): Int {
        var lo = 0
        var hi = allItems.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (allItems[mid].timeSec < positionSec) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun setDanmakuList(items: List<DanmakuItem>) {
        allItems = items
        clearActive()
        nextIndex = 0
        lastPositionSec = 0.0
        stopVsync()
        invalidate()
    }

    fun updateDanmakuListKeepActive(items: List<DanmakuItem>, positionSec: Double) {
        allItems = items
        nextIndex = findFirstIndexAtOrAfter(positionSec)
    }

    fun pushLiveDanmaku(item: DanmakuItem) {
        if (!isAttachedToWindow || !isDanmakuVisible || width <= 0 || height <= 0 || active.size >= maxOnScreen) return
        if (isModeBlocked(item.mode)) return
        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)
        rebuildRowBusyMaps(maxRows)
        val tw = measureTextCached(item.text)
        val isFixed = item.mode == 4 || item.mode == 5
        val durationSec = if (isFixed) 3.6f / speedFactor.coerceAtMost(1.3f) else 7.5f / speedFactor
        val candSpeed = if (isFixed) 0f else (width + tw) / durationSec
        val row = pickAvailableRowFast(item.mode, maxRows, candSpeed)
        if (row >= 0) {
            val bmp = renderDanmakuBitmap(item.text, item.color, tw)
            active.add(
                ActiveDanmaku(
                    item = item,
                    row = row,
                    textWidth = tw,
                    x = if (isFixed) (width - tw) / 2f else width.toFloat(),
                    speedPxPerSec = candSpeed,
                    remainingSec = durationSec,
                    bitmap = bmp,
                    padPx = cachedPad.toFloat(),
                    baselineOffsetY = cachedBaseline
                )
            )
            isPlayingState = true
            startVsyncIfNeeded()
            invalidate()
        }
    }

    fun onSeekTo(positionSec: Double) {
        clearActive()
        lastPositionSec = positionSec
        nextIndex = findFirstIndexAtOrAfter(positionSec)
        stopVsync()
        invalidate()
    }

    fun updatePlayback(positionSec: Double, isPlaying: Boolean) {
        isPlayingState = isPlaying
        if (!isAttachedToWindow || !isDanmakuVisible || width <= 0 || height <= 0) {
            stopVsync()
            return
        }

        if (kotlin.math.abs(positionSec - lastPositionSec) > 2.5) {
            onSeekTo(positionSec)
        }
        lastPositionSec = positionSec

        if (!isPlaying) {
            stopVsync()
            return
        }

        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)

        var rowMapsBuilt = false
        var spawnedCount = 0

        while (nextIndex < allItems.size && allItems[nextIndex].timeSec <= positionSec && spawnedCount < MAX_SPAWN_PER_TICK) {
            val item = allItems[nextIndex]
            nextIndex++
            if (positionSec - item.timeSec > 1.0 || active.size >= maxOnScreen) continue
            if (isModeBlocked(item.mode)) continue

            if (!rowMapsBuilt) {
                rebuildRowBusyMaps(maxRows)
                rowMapsBuilt = true
            }
            val tw = measureTextCached(item.text)
            val candDurationSec = 7.5f / speedFactor
            val candSpeed = if (item.mode == 4 || item.mode == 5) 0f else (width + tw) / candDurationSec
            val row = pickAvailableRowFast(item.mode, maxRows, candSpeed)
            if (row >= 0) {
                val bmp = renderDanmakuBitmap(item.text, item.color, tw)
                if (item.mode == 4 || item.mode == 5) {
                    active.add(
                        ActiveDanmaku(
                            item = item,
                            row = row,
                            textWidth = tw,
                            x = (width - tw) / 2f,
                            speedPxPerSec = 0f,
                            remainingSec = 3.6f / speedFactor.coerceAtMost(1.3f),
                            bitmap = bmp,
                            padPx = cachedPad.toFloat(),
                            baselineOffsetY = cachedBaseline
                        )
                    )
                    if (item.mode == 5) topRowBusy[row] = true else bottomRowBusy[row] = true
                } else {
                    val durationSec = 7.5f / speedFactor
                    val speed = (width + tw) / durationSec
                    active.add(
                        ActiveDanmaku(
                            item = item,
                            row = row,
                            textWidth = tw,
                            x = width.toFloat(),
                            speedPxPerSec = speed,
                            remainingSec = durationSec,
                            bitmap = bmp,
                            padPx = cachedPad.toFloat(),
                            baselineOffsetY = cachedBaseline
                        )
                    )
                    scrollRowBusy[row] = true
                }
                spawnedCount++
            }
        }

        if (active.isNotEmpty()) {
            startVsyncIfNeeded()
            if (spawnedCount > 0) invalidate()
        }
    }

    private fun rebuildRowBusyMaps(maxRows: Int) {
        if (scrollRowBusy.size < maxRows) {
            scrollRowBusy = BooleanArray(maxRows)
            topRowBusy = BooleanArray(maxRows)
            bottomRowBusy = BooleanArray(maxRows)
        } else {
            scrollRowBusy.fill(false, 0, maxRows)
            topRowBusy.fill(false, 0, maxRows)
            bottomRowBusy.fill(false, 0, maxRows)
        }
        if (scrollRowRightmostTailX.size < maxRows) {
            scrollRowRightmostTailX = FloatArray(maxRows) { -1f }
            scrollRowRightmostSpeed = FloatArray(maxRows)
        } else {
            scrollRowRightmostTailX.fill(-1f, 0, maxRows)
            scrollRowRightmostSpeed.fill(0f, 0, maxRows)
        }
        val thresholdX = width * 0.85f
        for (i in 0 until active.size) {
            val d = active[i]
            if (d.row < 0 || d.row >= maxRows) continue
            when (d.item.mode) {
                5 -> topRowBusy[d.row] = true
                4 -> bottomRowBusy[d.row] = true
                else -> {
                    if (d.x + d.textWidth > thresholdX) scrollRowBusy[d.row] = true
                    val tailX = d.x + d.textWidth + 28f
                    if (tailX > scrollRowRightmostTailX[d.row]) {
                        scrollRowRightmostTailX[d.row] = tailX
                        scrollRowRightmostSpeed[d.row] = d.speedPxPerSec
                    }
                }
            }
        }
    }

    private fun canFitScrollInRow(row: Int, newSpeedPxPerSec: Float): Boolean {
        if (scrollRowBusy[row]) return false
        return canFitScrollTail(
            scrollRowRightmostTailX[row],
            scrollRowRightmostSpeed[row],
            width.toFloat(),
            newSpeedPxPerSec
        )
    }

    private fun pickAvailableRowFast(mode: Int, maxRows: Int, newSpeedPxPerSec: Float = 0f): Int {
        if (mode != 4 && mode != 5 && newSpeedPxPerSec > 0f) {
            for (row in 0 until maxRows) {
                if (canFitScrollInRow(row, newSpeedPxPerSec)) return row
            }
            return -1
        }
        val arr = when (mode) {
            5 -> topRowBusy
            4 -> bottomRowBusy
            else -> scrollRowBusy
        }
        for (row in 0 until maxRows) {
            if (!arr[row]) return row
        }
        return -1
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isDanmakuVisible || active.isEmpty()) return
        val lineHeight = cachedLineHeight
        val topMargin = cachedTopMargin
        val drawStroke = cachedDrawStroke
        for (i in 0 until active.size) {
            val d = active[i]
            val y = if (d.item.mode == 4) {
                height - 24f - d.row * lineHeight
            } else {
                topMargin + d.row * lineHeight
            }
            val bmp = d.bitmap
            if (bmp != null && !bmp.isRecycled) {
                canvas.drawBitmap(bmp, d.x - d.padPx, y - d.baselineOffsetY, bitmapPaint)
            } else {
                textPaint.color = d.item.color
                textPaint.alpha = bitmapPaint.alpha
                strokePaint.alpha = bitmapPaint.alpha
                if (drawStroke) {
                    canvas.drawText(d.item.text, d.x, y, strokePaint)
                }
                canvas.drawText(d.item.text, d.x, y, textPaint)
                textPaint.alpha = 255
                strokePaint.alpha = 255
            }
        }
    }
}
