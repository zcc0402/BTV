package com.bililitetv.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.bililitetv.R

/**
 * Minimalist tvOS-style floating dark capsule toast.
 * Replaces dated stock Android system toasts with a crisp, non-intrusive top-center pill.
 */
object TvToast {

    private const val VIEW_TAG = "btv_floating_toast_pill"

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
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            val decor = activity.window?.decorView as? FrameLayout ?: return@runOnUiThread
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            val pill = (decor.findViewWithTag<TextView>(VIEW_TAG)) ?: TextView(activity).apply {
                tag = VIEW_TAG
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

            pill.text = message
            pill.animate().cancel()
            val prevHide = pill.getTag(R.id.tvSponsorNotice) as? Runnable
            if (prevHide != null) pill.removeCallbacks(prevHide)

            pill.visibility = View.VISIBLE
            pill.alpha = 0f
            pill.translationY = -dp(8).toFloat()
            pill.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()

            val hideRunnable = Runnable {
                pill.animate()
                    .alpha(0f)
                    .translationY(-dp(6).toFloat())
                    .setDuration(220L)
                    .withEndAction { pill.visibility = View.GONE }
                    .start()
            }
            pill.setTag(R.id.tvSponsorNotice, hideRunnable)
            pill.postDelayed(hideRunnable, durationMs)
        }
    }
}
