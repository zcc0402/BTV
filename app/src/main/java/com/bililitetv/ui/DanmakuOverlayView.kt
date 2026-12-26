package com.bililitetv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import com.bililitetv.model.DanmakuItem

/**
 * Lightweight 60fps native Android View danmaku renderer with O(log N) seek lookup,
 * O(N + R) row collision check, and zero idle redraws.
 */
class DanmakuOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private data class ActiveDanmaku(
        val item: DanmakuItem,
        val row: Int,
        val textWidth: Float,
        var x: Float,
        val speedPxPerSec: Float,
        var remainingSec: Float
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

    private var allItems: List<DanmakuItem> = emptyList()
    private val active = mutableListOf<ActiveDanmaku>()
    private var nextIndex = 0
    private var lastPositionSec = 0.0
    private var lastFrameMs = 0L

    // Reusable collision buffers to avoid per-frame allocations
    private var scrollRowBusy = BooleanArray(32)
    private var topRowBusy = BooleanArray(32)
    private var bottomRowBusy = BooleanArray(32)

    var isDanmakuVisible: Boolean = true
        set(value) {
            field = value
            if (!value) {
                active.clear()
                lastFrameMs = 0L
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
        textPaint.typeface = tf
        strokePaint.typeface = tf
        textPaint.textSize = px
        strokePaint.textSize = px
        strokePaint.strokeWidth = strokeWidthPx.coerceIn(1f, 8f)
        alpha = alphaRatio.coerceIn(0.2f, 1.0f)
        areaRatio = displayAreaRatio.coerceIn(0.25f, 1.0f)
        this.speedFactor = speedFactor.coerceIn(0.5f, 2.0f)
        this.maxOnScreen = maxOnScreen.coerceIn(10, 100)
        this.lineSpacingFactor = lineSpacing.coerceIn(1.05f, 1.8f)
        this.blockTop = blockTop
        this.blockBottom = blockBottom
        this.blockScroll = blockScroll
        if (blockTop || blockBottom || blockScroll) {
            active.removeAll { isModeBlocked(it.item.mode) }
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
        active.clear()
        nextIndex = 0
        lastPositionSec = 0.0
        lastFrameMs = 0L
        invalidate()
    }

    fun updateDanmakuListKeepActive(items: List<DanmakuItem>, positionSec: Double) {
        allItems = items
        nextIndex = findFirstIndexAtOrAfter(positionSec)
    }

    fun pushLiveDanmaku(item: DanmakuItem) {
        if (!isDanmakuVisible || width <= 0 || height <= 0 || active.size >= maxOnScreen) return
        if (isModeBlocked(item.mode)) return
        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)
        rebuildRowBusyMaps(maxRows)
        val tw = textPaint.measureText(item.text)
        val durationSec = 7.5f / speedFactor
        val candSpeed = (width + tw) / durationSec
        val row = pickAvailableRowFast(item.mode, maxRows, candSpeed)
        if (row >= 0) {
            active.add(
                ActiveDanmaku(
                    item = item,
                    row = row,
                    textWidth = tw,
                    x = width.toFloat(),
                    speedPxPerSec = (width + tw) / durationSec,
                    remainingSec = durationSec
                )
            )
            invalidate()
        }
    }

    fun onSeekTo(positionSec: Double) {
        active.clear()
        lastPositionSec = positionSec
        lastFrameMs = 0L
        nextIndex = findFirstIndexAtOrAfter(positionSec)
        invalidate()
    }

    fun updatePlayback(positionSec: Double, isPlaying: Boolean) {
        if (!isDanmakuVisible || width <= 0 || height <= 0) return

        if (kotlin.math.abs(positionSec - lastPositionSec) > 2.5) {
            onSeekTo(positionSec)
        }
        lastPositionSec = positionSec

        if (!isPlaying) {
            lastFrameMs = 0L
            return
        }

        val nowMs = System.currentTimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((nowMs - lastFrameMs) / 1000f).coerceIn(0f, 0.1f)
        lastFrameMs = nowMs

        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)

        val hadActive = active.isNotEmpty()
        var rowMapsBuilt = false

        while (nextIndex < allItems.size && allItems[nextIndex].timeSec <= positionSec) {
            val item = allItems[nextIndex]
            nextIndex++
            if (positionSec - item.timeSec > 1.0 || active.size >= maxOnScreen) continue
            if (isModeBlocked(item.mode)) continue

            if (!rowMapsBuilt) {
                rebuildRowBusyMaps(maxRows)
                rowMapsBuilt = true
            }
            val tw = textPaint.measureText(item.text)
            val candDurationSec = 7.5f / speedFactor
            val candSpeed = if (item.mode == 4 || item.mode == 5) 0f else (width + tw) / candDurationSec
            val row = pickAvailableRowFast(item.mode, maxRows, candSpeed)
            if (row >= 0) {
                if (item.mode == 4 || item.mode == 5) {
                    active.add(
                        ActiveDanmaku(
                            item = item,
                            row = row,
                            textWidth = tw,
                            x = (width - tw) / 2f,
                            speedPxPerSec = 0f,
                            remainingSec = 3.6f / speedFactor.coerceAtMost(1.3f)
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
                            remainingSec = durationSec
                        )
                    )
                    scrollRowBusy[row] = true
                }
            }
        }

        val clampedPlaybackSpeed = playbackSpeed.coerceIn(0.5f, 4.0f)
        val it = active.iterator()
        while (it.hasNext()) {
            val d = it.next()
            if (d.item.mode == 4 || d.item.mode == 5) {
                d.remainingSec -= dtSec * clampedPlaybackSpeed
                if (d.remainingSec <= 0f) it.remove()
            } else {
                d.x -= d.speedPxPerSec * dtSec * clampedPlaybackSpeed
                if (d.x + d.textWidth < 0f) it.remove()
            }
        }

        if (hadActive || active.isNotEmpty()) {
            invalidate()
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
        val thresholdX = width * 0.85f
        for (i in 0 until active.size) {
            val d = active[i]
            if (d.row < 0 || d.row >= maxRows) continue
            when (d.item.mode) {
                5 -> topRowBusy[d.row] = true
                4 -> bottomRowBusy[d.row] = true
                else -> if (d.x + d.textWidth > thresholdX) scrollRowBusy[d.row] = true
            }
        }
    }

    private fun canFitScrollInRow(row: Int, newSpeedPxPerSec: Float): Boolean {
        if (scrollRowBusy[row]) return false
        val w = width.toFloat()
        val gapPx = 28f
        for (i in 0 until active.size) {
            val d = active[i]
            if (d.row != row || d.item.mode == 4 || d.item.mode == 5) continue
            val tailX = d.x + d.textWidth + gapPx
            if (tailX >= w) return false
            if (newSpeedPxPerSec > d.speedPxPerSec) {
                val distPx = (w - tailX).coerceAtLeast(0f)
                val catchUpSec = distPx / (newSpeedPxPerSec - d.speedPxPerSec)
                val prevExitSec = (d.x + d.textWidth) / d.speedPxPerSec.coerceAtLeast(1f)
                if (catchUpSec < prevExitSec) return false
            }
        }
        return true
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
        val lineHeight = textPaint.textSize * lineSpacingFactor
        val topMargin = textPaint.textSize + 12f
        val drawStroke = strokePaint.strokeWidth >= 1.2f
        for (i in 0 until active.size) {
            val d = active[i]
            val y = if (d.item.mode == 4) {
                height - 24f - d.row * lineHeight
            } else {
                topMargin + d.row * lineHeight
            }
            textPaint.color = d.item.color
            if (drawStroke) {
                canvas.drawText(d.item.text, d.x, y, strokePaint)
            }
            canvas.drawText(d.item.text, d.x, y, textPaint)
        }
    }
}
