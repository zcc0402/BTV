package com.bililitetv.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.bililitetv.R
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimalist tvOS-style floating dark capsule toast.
 * Uses a generation counter so rapid back-to-back toasts never get prematurely hidden
 * by a canceled fade-out animation.
 */
object TvToast {

    private data class ToastHolder(
        val pill: TextView,
        var hideRunnable: Runnable? = null,
        var generation: Long = 0L
    )

    private val holders = WeakHashMap<android.view.Window, ToastHolder>()
    private val overlayWindowStack = ArrayDeque<java.lang.ref.WeakReference<android.view.Window>>()
    private val genSeq = AtomicLong(0L)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun setOverlayWindow(window: android.view.Window?) {
        synchronized(overlayWindowStack) {
            overlayWindowStack.removeAll { it.get() == null || it.get() === window }
            if (window != null) {
                overlayWindowStack.addLast(java.lang.ref.WeakReference(window))
            }
        }
    }

    fun clearOverlayWindow(window: android.view.Window?) {
        synchronized(overlayWindowStack) {
            overlayWindowStack.removeAll { it.get() == null || (window != null && it.get() === window) }
        }
        if (window != null) {
            val cleanup = {
                holders.remove(window)?.let { holder ->
                    holder.hideRunnable?.let { holder.pill.removeCallbacks(it) }
                    holder.hideRunnable = null
                    holder.pill.animate().cancel()
                    (holder.pill.parent as? ViewGroup)?.removeView(holder.pill)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanup()
            } else {
                mainHandler.post { cleanup() }
            }
        }
    }

    private fun resolveActivity(context: Context): Activity? {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    fun show(context: Context, message: String, durationMs: Long = 2400L) {
        if (message.isBlank()) return
        val activity = resolveActivity(context)
        if (activity == null) {
            val appCtx = context.applicationContext ?: context
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
            } else {
                mainHandler.post {
                    Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()
            val minOverlayW = dp(420)
            val minOverlayH = dp(260)
            val targetWindow = synchronized(overlayWindowStack) {
                overlayWindowStack.removeAll { it.get() == null }
                overlayWindowStack.asReversed().firstNotNullOfOrNull { ref ->
                    ref.get()?.takeIf { win ->
                        val dv = win.decorView as? FrameLayout ?: return@takeIf false
                        if (!dv.isAttachedToWindow) return@takeIf false
                        val laidOut = dv.width > 0 && dv.height > 0
                        !laidOut || (dv.width >= minOverlayW && dv.height >= minOverlayH)
                    }
                }
            } ?: activity.window ?: return@runOnUiThread
            val decor = targetWindow.decorView as? FrameLayout ?: return@runOnUiThread
            if (!decor.isAttachedToWindow) return@runOnUiThread
            if (holders[targetWindow]?.pill?.parent == null) {
                holders.remove(targetWindow)
            }

            val holder = holders.getOrPut(targetWindow) {
                val winRef = java.lang.ref.WeakReference(targetWindow)
                val tv = TextView(activity).apply {
                    setBackgroundResource(R.drawable.toast_pill_bg)
                    setTextColor(Color.parseColor("#F3F6FB"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(dp(20), dp(10), dp(20), dp(10))
                    elevation = dp(12).toFloat()
                    maxWidth = dp(520)
                    gravity = Gravity.CENTER
                    val lp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    ).apply { topMargin = dp(28) }
                    decor.addView(this, lp)
                }
                val created = ToastHolder(tv)
                tv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        created.hideRunnable?.let { tv.removeCallbacks(it) }
                        created.hideRunnable = null
                        tv.animate().cancel()
                        winRef.get()?.let { win ->
                            if (holders[win] === created) holders.remove(win)
                            synchronized(overlayWindowStack) {
                                overlayWindowStack.removeAll { it.get() == null || it.get() === win }
                            }
                        }
                    }
                })
                created
            }

            val pill = holder.pill
            val myGen = genSeq.incrementAndGet()
            holder.generation = myGen
            holder.hideRunnable?.let { pill.removeCallbacks(it) }
            pill.animate().cancel()

            pill.text = message
            pill.visibility = View.VISIBLE
            pill.alpha = 0f
            pill.translationY = -dp(8).toFloat()
            pill.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()

            val hideRunnable = Runnable {
                if (holder.generation != myGen) return@Runnable
                pill.animate()
                    .alpha(0f)
                    .translationY(-dp(6).toFloat())
                    .setDuration(220L)
                    .withEndAction {
                        if (holder.generation == myGen) {
                            pill.visibility = View.GONE
                        }
                    }
                    .start()
            }
            holder.hideRunnable = hideRunnable
            pill.postDelayed(hideRunnable, durationMs)
        }
    }
}
