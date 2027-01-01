package com.bililitetv.util

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Apple TV-style dynamic ambient glow backdrop.
 * Debounced cleanly so fast D-pad browsing never triggers background image decoding
 * or 4K full-screen GradientDrawable shader rebuilds.
 */
class AmbientBackdropHelper(
    context: Context,
    private val scope: CoroutineScope,
    private val targetView: View
) {

    companion object {
        internal const val MAX_COLOR_CACHE_SIZE = 128
        internal const val MIN_GLOW_CHANNEL_DELTA = 6

        internal fun shouldAnimateGlow(
            fromColor: Int,
            toColor: Int,
            minChannelDelta: Int = MIN_GLOW_CHANNEL_DELTA
        ): Boolean {
            val dr = kotlin.math.abs(((fromColor ushr 16) and 0xFF) - ((toColor ushr 16) and 0xFF))
            val dg = kotlin.math.abs(((fromColor ushr 8) and 0xFF) - ((toColor ushr 8) and 0xFF))
            val db = kotlin.math.abs((fromColor and 0xFF) - (toColor and 0xFF))
            return maxOf(dr, dg, db) >= minChannelDelta
        }
    }

    private val appContext: Context = context.applicationContext
    private val baseColor = Color.parseColor("#000000")
    private var currentGlowColor = Color.parseColor("#121214")
    private val argbEvaluator = ArgbEvaluator()
    private val gradientColors = intArrayOf(currentGlowColor, baseColor, baseColor)
    private val accentColorCache = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
            size > MAX_COLOR_CACHE_SIZE
    }
    private val bgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        gradientColors
    )
    private var attached = false
    @Volatile
    private var released = false
    private var sampleJob: Job? = null
    private var animator: ValueAnimator? = null
    private var lastUrl: String = ""

    fun onFocusCover(coverUrl: String) {
        if (released || coverUrl.isBlank() || coverUrl == lastUrl) return
        lastUrl = coverUrl
        val normalizedUrl = ImageUrlOptimizer.forMiniCover(coverUrl)
        sampleJob?.cancel()
        sampleJob = scope.launch {
            // Wait until user actually rests on a card so rapid D-pad movement stays 60fps
            delay(380L)
            if (released) return@launch
            val cached = synchronized(accentColorCache) { accentColorCache[normalizedUrl] }
            val accent = cached ?: (sampleAccentColor(normalizedUrl)?.also { color ->
                synchronized(accentColorCache) {
                    accentColorCache[normalizedUrl] = color
                }
            } ?: return@launch)
            if (!released && shouldAnimateGlow(currentGlowColor, accent)) {
                animateGlowTo(accent)
            }
        }
    }

    fun release() {
        released = true
        sampleJob?.cancel()
        sampleJob = null
        animator?.cancel()
        animator = null
    }

    private suspend fun sampleAccentColor(url: String): Int? = withContext(Dispatchers.IO) {
        try {
            val req = ImageRequest.Builder(appContext)
                .data(url)
                .size(24, 24)
                .allowHardware(false)
                .build()
            val bmp = (appContext.imageLoader.execute(req).drawable as? BitmapDrawable)?.bitmap
                ?: return@withContext null
            extractMutedGlow(bmp)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractMutedGlow(bmp: Bitmap): Int {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return Color.parseColor("#121214")
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0L
        val stepX = (bmp.width / 8).coerceAtLeast(1)
        val stepY = (bmp.height / 8).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                if (maxC > 40 && (maxC - minC) > 16) {
                    rSum += r
                    gSum += g
                    bSum += b
                    count++
                }
                x += stepX
            }
            y += stepY
        }
        if (count == 0L) return Color.parseColor("#121214")
        val hsv = FloatArray(3)
        Color.RGBToHSV((rSum / count).toInt(), (gSum / count).toInt(), (bSum / count).toInt(), hsv)
        hsv[1] = hsv[1].coerceIn(0.22f, 0.52f)
        hsv[2] = 0.24f
        return Color.HSVToColor(hsv)
    }

    private fun animateGlowTo(targetColor: Int) {
        if (released || !targetView.isAttachedToWindow) return
        if (!attached) {
            targetView.background = bgDrawable
            attached = true
        }
        animator?.cancel()
        val from = currentGlowColor
        var lastApplied = from
        animator = ValueAnimator.ofObject(argbEvaluator, from, targetColor).apply {
            duration = 240L
            addUpdateListener { va ->
                if (released || !targetView.isAttachedToWindow) {
                    va.cancel()
                    return@addUpdateListener
                }
                val c = va.animatedValue as Int
                if (c != lastApplied) {
                    lastApplied = c
                    currentGlowColor = c
                    gradientColors[0] = c
                    bgDrawable.colors = gradientColors
                }
            }
            start()
        }
    }
}
