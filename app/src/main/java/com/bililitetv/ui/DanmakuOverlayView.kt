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
 * Lightweight 60fps native Android View danmaku renderer with rich TV customization.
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

    var isDanmakuVisible: Boolean = true
        set(value) {
            field = value
            if (!value) active.clear()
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

    fun setDanmakuList(items: List<DanmakuItem>) {
        allItems = items
        active.clear()
        nextIndex = 0
        lastPositionSec = 0.0
        invalidate()
    }

    fun updateDanmakuListKeepActive(items: List<DanmakuItem>, positionSec: Double) {
        allItems = items
        nextIndex = allItems.indexOfFirst { it.timeSec >= positionSec }.let {
            if (it < 0) allItems.size else it
        }
    }

    fun pushLiveDanmaku(item: DanmakuItem) {
        if (!isDanmakuVisible || width <= 0 || height <= 0 || active.size >= maxOnScreen) return
        if (isModeBlocked(item.mode)) return
        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)
        val tw = textPaint.measureText(item.text)
        val row = pickAvailableRow(item.mode, maxRows)
        if (row >= 0) {
            val durationSec = 7.5f / speedFactor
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
        nextIndex = allItems.indexOfFirst { it.timeSec >= positionSec }.let {
            if (it < 0) allItems.size else it
        }
        invalidate()
    }

    fun updatePlayback(positionSec: Double, isPlaying: Boolean) {
        if (!isDanmakuVisible || width <= 0 || height <= 0) return

        if (kotlin.math.abs(positionSec - lastPositionSec) > 2.5) {
            onSeekTo(positionSec)
        }
        lastPositionSec = positionSec

        val nowMs = System.currentTimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((nowMs - lastFrameMs) / 1000f).coerceIn(0f, 0.1f)
        lastFrameMs = nowMs

        if (!isPlaying) return

        val lineHeight = textPaint.textSize * lineSpacingFactor
        val maxRows = ((height * areaRatio) / lineHeight).toInt().coerceAtLeast(3)

        while (nextIndex < allItems.size && allItems[nextIndex].timeSec <= positionSec) {
            val item = allItems[nextIndex]
            nextIndex++
            if (positionSec - item.timeSec > 1.0 || active.size >= maxOnScreen) continue
            if (isModeBlocked(item.mode)) continue

            val tw = textPaint.measureText(item.text)
            val row = pickAvailableRow(item.mode, maxRows)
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
                }
            }
        }

        val it = active.iterator()
        while (it.hasNext()) {
            val d = it.next()
            if (d.item.mode == 4 || d.item.mode == 5) {
                d.remainingSec -= dtSec * playbackSpeed.coerceIn(0.5f, 4.0f)
                if (d.remainingSec <= 0f) it.remove()
            } else {
                d.x -= d.speedPxPerSec * dtSec * playbackSpeed.coerceIn(0.5f, 4.0f)
                if (d.x + d.textWidth < 0f) it.remove()
            }
        }
        invalidate()
    }

    private fun pickAvailableRow(mode: Int, maxRows: Int): Int {
        for (row in 0 until maxRows) {
            val busy = active.any { d ->
                d.row == row && when (mode) {
                    4, 5 -> d.item.mode == mode
                    else -> d.item.mode != 4 && d.item.mode != 5 && (d.x + d.textWidth > width * 0.85f)
                }
            }
            if (!busy) return row
        }
        return -1
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!isDanmakuVisible || active.isEmpty()) return
        val lineHeight = textPaint.textSize * lineSpacingFactor
        val topMargin = textPaint.textSize + 12f
        for (d in active) {
            val y = if (d.item.mode == 4) {
                height - 24f - d.row * lineHeight
            } else {
                topMargin + d.row * lineHeight
            }
            textPaint.color = d.item.color
            canvas.drawText(d.item.text, d.x, y, strokePaint)
            canvas.drawText(d.item.text, d.x, y, textPaint)
        }
    }
}
