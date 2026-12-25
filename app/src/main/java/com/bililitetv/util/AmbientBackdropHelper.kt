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
 * Samples a tiny 24x24 thumbnail from the focused card and smoothly cross-fades
 * a low-saturation radial gradient over the pure OLED dark TV background.
 */
class AmbientBackdropHelper(
    private val context: Context,
    private val scope: CoroutineScope,
    private val targetView: View
) {

    private val baseColor = Color.parseColor("#000000")
    private var currentGlowColor = Color.parseColor("#121214")
    private val bgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(currentGlowColor, baseColor, baseColor)
    )
    private var attached = false
    private var sampleJob: Job? = null
    private var animator: ValueAnimator? = null
    private var lastUrl: String = ""

    fun onFocusCover(coverUrl: String) {
        if (coverUrl.isBlank() || coverUrl == lastUrl) return
        lastUrl = coverUrl
        sampleJob?.cancel()
        sampleJob = scope.launch {
            delay(180L)
            val accent = sampleAccentColor(coverUrl) ?: return@launch
            animateGlowTo(accent)
        }
    }

    fun release() {
        sampleJob?.cancel()
        animator?.cancel()
        animator = null
    }

    private suspend fun sampleAccentColor(url: String): Int? = withContext(Dispatchers.IO) {
        runCatching {
            val req = ImageRequest.Builder(context)
                .data(url)
                .size(24, 24)
                .allowHardware(false)
                .build()
            val bmp = (context.imageLoader.execute(req).drawable as? BitmapDrawable)?.bitmap
                ?: return@withContext null
            extractMutedGlow(bmp)
        }.getOrNull()
    }

    private fun extractMutedGlow(bmp: Bitmap): Int {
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
        hsv[2] = 0.24f // Deep cinematic glow so white TV text stays razor-sharp
        return Color.HSVToColor(hsv)
    }

    private fun animateGlowTo(targetColor: Int) {
        if (!attached) {
            targetView.background = bgDrawable
            attached = true
        }
        animator?.cancel()
        val from = currentGlowColor
        animator = ValueAnimator.ofObject(ArgbEvaluator(), from, targetColor).apply {
            duration = 420L
            addUpdateListener { va ->
                val c = va.animatedValue as Int
                currentGlowColor = c
                bgDrawable.colors = intArrayOf(c, baseColor, baseColor)
            }
            start()
        }
    }
}
