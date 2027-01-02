package com.bililitetv.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.bililitetv.model.SkipSegment

/**
 * Minimalist cinema seek bar with buffered track, SponsorBlock segment highlights,
 * crisp white progress, chapter tick markers, and clear TV focus feedback.
 */
class ChapterProgressBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class SegmentSpan(val startFrac: Float, val endFrac: Float, val color: Int)

    companion object {
        private val COLOR_SPONSOR = Color.parseColor("#E6F59E0B")
        private val COLOR_SELFPROMO = Color.parseColor("#CC67E8F9")
        private val COLOR_SKIP_DEFAULT = Color.parseColor("#CC34D399")
    }

    private val density = resources.displayMetrics.density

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
    private var lastSkipSegmentsRef: List<SkipSegment>? = null
    private var lastSkipDurationSec: Double = -1.0
    private var heatmapCurve: FloatArray = FloatArray(0)
    private val heatmapFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22FFFFFF")
        style = Paint.Style.FILL
    }
    private val heatmapStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val heatmapPlayedFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4D22D3EE")
        style = Paint.Style.FILL
    }
    private val heatmapPlayedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 1.35f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val heatmapFillPath = Path()
    private val heatmapStrokePath = Path()
    private var heatmapPathDirty = true
    private var cachedHeatmapW = -1f
    private var cachedHeatmapH = -1f
    private var cachedHeatmapFocused = false
    private var abLoopStartFrac: Float = -1f
    private var abLoopEndFrac: Float = -1f
    private val abLoopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#D922D3EE")
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38FFFFFF")
    }
    private val bufferPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66DCE4F0")
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
    }
    private val segmentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chapterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }
    private val thumbGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#55FFFFFF")
    }
    private val rect = RectF()

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    fun setAbLoopRange(startFrac: Float?, endFrac: Float?) {
        val s = startFrac?.coerceIn(0f, 1f) ?: -1f
        val e = endFrac?.coerceIn(0f, 1f) ?: -1f
        if (abLoopStartFrac != s || abLoopEndFrac != e) {
            abLoopStartFrac = s
            abLoopEndFrac = e
            invalidate()
        }
    }

    fun setHeatmapCurve(curve: FloatArray) {
        if (heatmapCurve.contentEquals(curve)) return
        heatmapCurve = curve
        heatmapPathDirty = true
        invalidate()
    }

    private fun rebuildHeatmapPathsIfNeeded(w: Float, h: Float, focused: Boolean, curveBaseY: Float, curveMaxH: Float) {
        if (!heatmapPathDirty && cachedHeatmapW == w && cachedHeatmapH == h && cachedHeatmapFocused == focused) return
        heatmapPathDirty = false
        cachedHeatmapW = w
        cachedHeatmapH = h
        cachedHeatmapFocused = focused

        val n = heatmapCurve.size
        heatmapStrokePath.reset()
        heatmapFillPath.reset()
        if (n < 4) return

        // Align bucket i strictly to its timeline center ((i + 0.5) / n) * w so peaks match seekbar ticks
        val bucketW = w / n.toFloat()
        val x0 = bucketW * 0.5f
        val y0 = curveBaseY - heatmapCurve[0] * curveMaxH
        heatmapStrokePath.moveTo(0f, curveBaseY)
        heatmapFillPath.moveTo(0f, curveBaseY)
        heatmapStrokePath.quadTo(x0 * 0.5f, y0, x0, y0)
        heatmapFillPath.quadTo(x0 * 0.5f, y0, x0, y0)

        var prevX = x0
        var prevY = y0
        for (i in 1 until n) {
            val cx = (i + 0.5f) * bucketW
            val cy = curveBaseY - heatmapCurve[i] * curveMaxH
            val ctrlX = (prevX + cx) * 0.5f
            heatmapStrokePath.cubicTo(ctrlX, prevY, ctrlX, cy, cx, cy)
            heatmapFillPath.cubicTo(ctrlX, prevY, ctrlX, cy, cx, cy)
            prevX = cx
            prevY = cy
        }
        heatmapStrokePath.quadTo((prevX + w) * 0.5f, prevY, w, curveBaseY)
        heatmapFillPath.quadTo((prevX + w) * 0.5f, prevY, w, curveBaseY)
        heatmapFillPath.close()
    }

    fun setChapterFractions(fractions: List<Float>) {
        val filtered = fractions.filter { it > 0.01f && it < 0.99f }
        if (filtered == chapterFractions) return
        chapterFractions = filtered
        invalidate()
    }

    fun setSkipSegments(segments: List<SkipSegment>, durationSec: Double) {
        if (segments === lastSkipSegmentsRef && durationSec == lastSkipDurationSec) return
        lastSkipSegmentsRef = segments
        lastSkipDurationSec = durationSec
        if (segments.isEmpty() || durationSec <= 1.0) {
            if (skipSpans.isNotEmpty()) {
                skipSpans = emptyList()
                invalidate()
            }
            return
        }
        val nextSpans = segments.mapNotNull { seg ->
            val s = (seg.startSec / durationSec).toFloat().coerceIn(0f, 1f)
            val e = (seg.endSec / durationSec).toFloat().coerceIn(0f, 1f)
            if (e <= s) null else {
                val c = when (seg.category) {
                   "sponsor" -> COLOR_SPONSOR
                    "selfpromo" -> COLOR_SELFPROMO
                    else -> COLOR_SKIP_DEFAULT
                }
                SegmentSpan(s, e, c)
            }
        }
        if (nextSpans == skipSpans) return
        skipSpans = nextSpans
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val focused = isFocused
        val barH = ((if (focused) 6.5f else 4.5f) * density).coerceAtMost(h)
        val hasHeatmapRoom = h >= 24f * density
        val trackCenterY = if (hasHeatmapRoom) h - (8.5f * density) else h / 2f
        val top = (trackCenterY - barH / 2f).coerceAtLeast(0f)
        val bottom = (top + barH).coerceAtMost(h)
        val radius = barH / 2f

        val pw = w * (progress.toFloat() / max.toFloat())

        // Smooth Bilibili-style danmaku density heatmap curve above the seek track (cached path + played highlight)
        if (hasHeatmapRoom && heatmapCurve.size >= 4) {
            val curveBaseY = top - 2.5f * density
            val curveMaxH = (curveBaseY - 2f * density).coerceAtLeast(4f * density)
            rebuildHeatmapPathsIfNeeded(w, h, focused, curveBaseY, curveMaxH)
            val clipBottom = curveBaseY + 1.5f * density
            if (pw > 0f) {
                val savePlayed = canvas.save()
                canvas.clipRect(0f, 0f, pw.coerceAtMost(w), clipBottom)
                canvas.drawPath(heatmapFillPath, heatmapPlayedFillPaint)
                canvas.drawPath(heatmapStrokePath, heatmapPlayedStrokePaint)
                canvas.restoreToCount(savePlayed)
            }
            if (pw < w) {
                val saveUnplayed = canvas.save()
                canvas.clipRect(pw.coerceAtLeast(0f), 0f, w, clipBottom)
                canvas.drawPath(heatmapFillPath, heatmapFillPaint)
                canvas.drawPath(heatmapStrokePath, heatmapStrokePaint)
                canvas.restoreToCount(saveUnplayed)
            }
        }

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

        // A-B loop range highlight
        if (abLoopStartFrac >= 0f) {
            val sx = w * abLoopStartFrac
            if (abLoopEndFrac > abLoopStartFrac) {
                val ex = (w * abLoopEndFrac).coerceAtLeast(sx + 4f * density)
                rect.set(sx, top, ex, bottom)
                canvas.drawRoundRect(rect, radius, radius, abLoopPaint)
            }
            val markerW = 3f * density
            val markerTop = (top - 3f * density).coerceAtLeast(0f)
            val markerBottom = (bottom + 3f * density).coerceAtMost(h)
            rect.set(sx - markerW / 2f, markerTop, sx + markerW / 2f, markerBottom)
            canvas.drawRoundRect(rect, markerW / 2f, markerW / 2f, abLoopPaint)
            if (abLoopEndFrac > abLoopStartFrac) {
                val ex = w * abLoopEndFrac
                rect.set(ex - markerW / 2f, markerTop, ex + markerW / 2f, markerBottom)
                canvas.drawRoundRect(rect, markerW / 2f, markerW / 2f, abLoopPaint)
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

        // Minimalist thumb dot (expands with subtle halo when focused on TV)
        val thumbR = ((if (focused) 6.0f else 4.2f) * density).coerceAtMost(h / 2f)
        val tx = pw.coerceIn(thumbR, (w - thumbR).coerceAtLeast(thumbR))
        val thumbCenterY = (top + bottom) * 0.5f
        if (focused) {
            canvas.drawCircle(tx, thumbCenterY, (thumbR + 3f * density).coerceAtMost(h / 2f), thumbGlowPaint)
        }
        canvas.drawCircle(tx, thumbCenterY, thumbR, thumbPaint)
    }
}
