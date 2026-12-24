package com.bililitetv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.bililitetv.model.SkipSegment

/**
 * Minimalist cinema seek bar with buffered track, SponsorBlock segment highlights,
 * crisp white progress, and chapter tick markers.
 */
class ChapterProgressBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class SegmentSpan(val startFrac: Float, val endFrac: Float, val color: Int)

    var max: Int = 1000
        set(value) {
            field = value.coerceAtLeast(1)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    var secondaryProgress: Int = 0
        set(value) {
            val clamped = value.coerceIn(0, max)
            if (field != clamped) {
                field = clamped
                invalidate()
            }
        }

    private var chapterFractions: List<Float> = emptyList()
    private var skipSpans: List<SegmentSpan> = emptyList()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38FFFFFF")
    }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66DCE4F0")
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F8FC")
    }
    private val segmentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chapterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FB7299")
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val rect = RectF()

    fun setChapterFractions(fractions: List<Float>) {
        chapterFractions = fractions.filter { it > 0.01f && it < 0.99f }
        invalidate()
    }

    fun setSkipSegments(segments: List<SkipSegment>, durationSec: Double) {
        if (segments.isEmpty() || durationSec <= 1.0) {
            if (skipSpans.isNotEmpty()) {
                skipSpans = emptyList()
                invalidate()
            }
            return
        }
        skipSpans = segments.mapNotNull { seg ->
            val s = (seg.startSec / durationSec).toFloat().coerceIn(0f, 1f)
            val e = (seg.endSec / durationSec).toFloat().coerceIn(0f, 1f)
            if (e <= s) null else {
                val c = when (seg.category) {
                    "sponsor" -> Color.parseColor("#E6F59E0B")
                    "selfpromo" -> Color.parseColor("#CC38BDF8")
                    else -> Color.parseColor("#CC34D399")
                }
                SegmentSpan(s, e, c)
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val barH = (4.5f * density).coerceAtMost(h)
        val top = (h - barH) / 2f
        val bottom = top + barH
        val radius = barH / 2f

        // Background track
        rect.set(0f, top, w, bottom)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // Secondary buffered progress
        if (secondaryProgress > 0) {
            val bw = w * (secondaryProgress.toFloat() / max.toFloat())
            rect.set(0f, top, bw, bottom)
            canvas.drawRoundRect(rect, radius, radius, bufferPaint)
        }

        // Active playback progress
        val pw = w * (progress.toFloat() / max.toFloat())
        if (pw > 0f) {
            rect.set(0f, top, pw, bottom)
            canvas.drawRoundRect(rect, radius, radius, progressPaint)
        }

        // SponsorBlock skip segment highlights
        if (skipSpans.isNotEmpty()) {
            for (span in skipSpans) {
                val sx = w * span.startFrac
                val ex = (w * span.endFrac).coerceAtLeast(sx + 3f * density)
                segmentPaint.color = span.color
                rect.set(sx, top, ex, bottom)
                canvas.drawRoundRect(rect, radius, radius, segmentPaint)
            }
        }

        // Chapter tick markers
        if (chapterFractions.isNotEmpty()) {
            val tickW = 2.5f * density
            val tickTop = (top - 2f * density).coerceAtLeast(0f)
            val tickBottom = (bottom + 2f * density).coerceAtMost(h)
            for (frac in chapterFractions) {
                val cx = w * frac
                rect.set(cx - tickW / 2f, tickTop, cx + tickW / 2f, tickBottom)
                canvas.drawRoundRect(rect, tickW / 2f, tickW / 2f, chapterPaint)
            }
        }

        // Minimalist thumb dot
        val thumbR = (4.2f * density).coerceAtMost(h / 2f)
        val tx = pw.coerceIn(thumbR, (w - thumbR).coerceAtLeast(thumbR))
        canvas.drawCircle(tx, h / 2f, thumbR, thumbPaint)
    }
}
