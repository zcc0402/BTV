package com.bililitetv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.KeyEvent
import android.view.ViewGroup
import android.os.Build
import android.view.Window
import android.view.WindowManager
import com.bililitetv.BiliApp
import android.widget.Button
import android.graphics.Bitmap
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.bililitetv.R

/**
 * Apple TV style dark frosted glass modal dialogs (replaces jarring native white AlertDialogs).
 */
object TvDarkModal {

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun showChoiceList(
        context: Context,
        title: String,
        items: List<String>,
        initialSelectedIndex: Int = 0,
        onSelect: (Int) -> Unit
    ) {
        if (items.isEmpty()) return
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title).apply {
            clipChildren = false
            clipToPadding = false
        }

        val targetIdx = initialSelectedIndex.coerceIn(0, items.lastIndex)
        var targetBtn: Button? = null
        val scroll = ScrollView(context).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(dp(context, 6), dp(context, 4), dp(context, 6), dp(context, 4))
        }
        val listBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        items.forEachIndexed { idx, label ->
            val btn = Button(context).apply {
                text = label
                isAllCaps = false
                setTextColor(ContextCompat.getColorStateList(context, R.color.setting_row_text_color))
                setBackgroundResource(R.drawable.setting_row_bg)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
                isFocusable = true
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().cancel()
                    v.animate().scaleX(if (hasFocus) 1.02f else 1f).scaleY(if (hasFocus) 1.02f else 1f).setDuration(100L).start()
                }
                setOnClickListener {
                    dialog.dismiss()
                    onSelect(idx)
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 8) }
            listBox.addView(btn, lp)
            if (idx == targetIdx) targetBtn = btn
        }
        scroll.addView(listBox)
        val dynamicHeightDp = (items.size * 56).coerceIn(64, 300)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, dynamicHeightDp)))
        root.alpha = 0f
        root.scaleX = 0.96f
        root.scaleY = 0.96f
        dialog.setContentView(root)
        if (!safeShow(context, dialog)) return
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        targetBtn?.let { btn ->
            scroll.post {
                if (!dialog.isShowing || !btn.isAttachedToWindow) return@post
                btn.requestFocus()
                scroll.smoothScrollTo(0, (btn.top - dp(context, 90)).coerceAtLeast(0))
            }
        }
    }

    fun showMessage(
        context: Context,
        title: String,
        message: String,
        positiveLabel: String? = null,
        onPositive: (() -> Unit)? = null
    ) {
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title)

        val scroll = ScrollView(context).apply {
            isFocusable = true
            isVerticalScrollBarEnabled = true
        }
        val tv = TextView(context).apply {
            text = message
            textSize = 14f
            setLineSpacing(6f, 1f)
            setTextColor(Color.parseColor("#E5E5EA"))
        }
        scroll.addView(tv)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 250)))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(context, 14), 0, 0)
        }
        var primaryBtn: Button? = null
        if (positiveLabel != null && onPositive != null) {
            val posBtn = makePillButton(context, positiveLabel) {
                dialog.dismiss()
                onPositive()
            }
            primaryBtn = posBtn
            row.addView(posBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)).apply {
                marginEnd = dp(context, 10)
            })
        }
        val closeBtn = makePillButton(context, "关闭") { dialog.dismiss() }
        row.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)))
        root.addView(row)

        dialog.setContentView(root)
        if (!safeShow(context, dialog)) return
        (primaryBtn ?: closeBtn).requestFocus()
    }

    fun showTextInput(
        context: Context,
        title: String,
        initialText: String,
        hint: String,
        confirmLabel: String,
        onConfirm: (String) -> Unit
    ) {
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title)

        val edit = EditText(context).apply {
            setText(initialText)
            this.hint = hint
            setTextColor(Color.parseColor("#FFFFFF"))
            setHintTextColor(Color.parseColor("#8899B0"))
            setBackgroundResource(R.drawable.edit_pill_bg)
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12))
            isSingleLine = true
        }
        root.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(context, 16)
        })

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val okBtn = makePillButton(context, confirmLabel) {
            dialog.dismiss()
            onConfirm(edit.text.toString().trim())
        }
        val cancelBtn = makePillButton(context, "取消") { dialog.dismiss() }
        row.addView(okBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)).apply {
            marginEnd = dp(context, 10)
        })
        row.addView(cancelBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)))
        root.addView(row)

        dialog.setContentView(root)
        if (!safeShow(context, dialog)) return
        edit.requestFocus()
    }

    private fun resolveActivity(context: Context): android.app.Activity? {
        var ctx: Context? = context
        while (ctx is android.content.ContextWrapper) {
            if (ctx is android.app.Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    private fun safeShow(
        context: Context,
        dialog: Dialog,
        onDismiss: (() -> Unit)? = null,
        registerToastOverlay: Boolean = true
    ): Boolean {
        val act = resolveActivity(context)
        if (act != null && (act.isFinishing || act.isDestroyed)) {
            runCatching { onDismiss?.invoke() }
            return false
        }
        val owner = (act as? LifecycleOwner) ?: (context as? LifecycleOwner)
        val lifecycleObserver = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runCatching { if (dialog.isShowing) dialog.dismiss() }
            }
        }
        owner?.lifecycle?.addObserver(lifecycleObserver)
        dialog.setOnDismissListener {
            owner?.lifecycle?.removeObserver(lifecycleObserver)
            if (registerToastOverlay) TvToast.clearOverlayWindow(dialog.window)
            onDismiss?.invoke()
        }
        val shown = runCatching { dialog.show(); true }.getOrDefault(false)
        if (!shown) {
            owner?.lifecycle?.removeObserver(lifecycleObserver)
            runCatching { onDismiss?.invoke() }
            return false
        }
        if (registerToastOverlay) TvToast.setOverlayWindow(dialog.window)
        return true
    }

    private fun createBaseDialog(context: Context): Dialog {
        return Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(0.66f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && BiliApp.authStorage.blurEffectEnabled) {
                runCatching {
                    window?.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    window?.attributes = window?.attributes?.apply { blurBehindRadius = 36 }
                    window?.setBackgroundBlurRadius(36)
                }
            }
        }
    }

    private fun createContainer(context: Context, title: String): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.apple_glass_panel)
            setPadding(dp(context, 24), dp(context, 20), dp(context, 24), dp(context, 20))
            minimumWidth = dp(context, 480)
            addView(
                TextView(context).apply {
                    text = title
                    textSize = 18f
                    setTextColor(Color.parseColor("#FFFFFF"))
                    setPadding(0, 0, 0, dp(context, 12))
                }
            )
        }
    }

    private fun makePillButton(context: Context, label: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(context.resources.getColorStateList(R.color.pill_text_color, context.theme))
            setBackgroundResource(R.drawable.btn_focus_bg)
            setPadding(dp(context, 18), 0, dp(context, 18), 0)
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun showQrPrompt(
        context: Context,
        title: String,
        subtitle: String,
        qrBitmap: Bitmap?,
        onDismiss: () -> Unit = {}
    ): Dialog {
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 14))
        }
        if (qrBitmap != null) {
            val qrView = ImageView(context).apply {
                setImageBitmap(qrBitmap)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            }
            row.addView(qrView, LinearLayout.LayoutParams(dp(context, 168), dp(context, 168)).apply {
                marginEnd = dp(context, 18)
            })
        }
        val subTv = TextView(context).apply {
            text = subtitle
            textSize = 14f
            setLineSpacing(6f, 1f)
            setTextColor(Color.parseColor("#E5E5EA"))
        }
        row.addView(subTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        val closeBtn = makePillButton(context, "关闭") { dialog.dismiss() }
        root.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 42)))

        dialog.setContentView(root)
        if (!safeShow(context, dialog, onDismiss)) return dialog
        closeBtn.requestFocus()
        return dialog
    }

    fun showQrDiagnostic(
        context: Context,
        title: String,
        subtitle: String,
        qrBitmap: Bitmap?,
        logText: String,
        onClear: () -> Unit,
        onDismiss: () -> Unit
    ) {
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title)

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(context, 12))
        }
        if (qrBitmap != null) {
            val qrView = ImageView(context).apply {
                setImageBitmap(qrBitmap)
                setBackgroundColor(Color.WHITE)
                setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
            }
            topRow.addView(qrView, LinearLayout.LayoutParams(dp(context, 120), dp(context, 120)).apply {
                marginEnd = dp(context, 14)
            })
        }
        val subTv = TextView(context).apply {
            text = subtitle
            textSize = 13f
            setLineSpacing(4f, 1f)
            setTextColor(Color.parseColor("#8E8E93"))
        }
        topRow.addView(subTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(topRow)

        val scroll = ScrollView(context).apply {
            isFocusable = true
            isVerticalScrollBarEnabled = true
            setBackgroundResource(R.drawable.card_focus_bg)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val tv = TextView(context).apply {
            text = logText
            textSize = 11f
            setTextColor(Color.parseColor("#E5E5EA"))
        }
        scroll.addView(tv)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 190)))

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(context, 12), 0, 0)
        }
        val clearBtn = makePillButton(context, "清空日志") {
            onClear()
            tv.text = "日志已清空"
        }
        val closeBtn = makePillButton(context, "关闭") { dialog.dismiss() }
        btnRow.addView(clearBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 38)).apply {
            marginEnd = dp(context, 10)
        })
        btnRow.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 38)))
        root.addView(btnRow)

        dialog.setContentView(root)
        if (!safeShow(context, dialog, onDismiss)) return
        closeBtn.requestFocus()
    }

    /**
     * Apple TV / tvOS style bottom-docked floating glass action pill bar.
     * Keeps the upper 80% of video completely unobstructed and supports smooth horizontal D-pad navigation.
     */
    fun showBottomActionDock(
        context: Context,
        title: String,
        subtitle: String = "",
        items: List<String>,
        initialSelectedIndex: Int = 0,
        onSelect: (Int) -> Unit
    ) {
        if (items.isEmpty()) return
        val dialog = createBaseDialog(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(context, 22), dp(context, 14), dp(context, 22), dp(context, 16))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = title
            textSize = 14f
            setTextColor(Color.parseColor("#FFFFFF"))
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        headerRow.addView(titleTv)
        if (subtitle.isNotBlank()) {
            val subTv = TextView(context).apply {
                text = "  ·  $subtitle"
                textSize = 12f
                setTextColor(Color.parseColor("#8E8E93"))
            }
            headerRow.addView(subTv)
        }
        root.addView(
            headerRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(context, 12)
            }
        )

        val pillRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val hsv = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
            addView(pillRow)
        }
        val targetIdx = initialSelectedIndex.coerceIn(0, items.lastIndex)
        val pillButtons = mutableListOf<Button>()

        items.forEachIndexed { idx, label ->
            val btn = Button(context).apply {
                id = android.view.View.generateViewId()
                text = label
                isAllCaps = false
                textSize = 13.5f
                setTextColor(ContextCompat.getColorStateList(context, R.color.pill_text_color))
                setBackgroundResource(R.drawable.btn_focus_bg)
                setPadding(dp(context, 18), 0, dp(context, 18), 0)
                isFocusable = true
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().cancel()
                    v.animate()
                        .scaleX(if (hasFocus) 1.06f else 1f)
                        .scaleY(if (hasFocus) 1.06f else 1f)
                        .setDuration(if (hasFocus) 110L else 90L)
                        .setInterpolator(
                            if (hasFocus) android.view.animation.OvershootInterpolator(1.15f)
                            else android.view.animation.DecelerateInterpolator()
                        )
                        .start()
                    if (hasFocus && hsv.width > 0) {
                        val targetScroll = (v.left - hsv.width / 2 + v.width / 2).coerceAtLeast(0)
                        hsv.smoothScrollTo(targetScroll, 0)
                    }
                }
                setOnClickListener {
                    dialog.dismiss()
                    onSelect(idx)
                }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)).apply {
                if (idx < items.lastIndex) marginEnd = dp(context, 10)
            }
            pillRow.addView(btn, lp)
            pillButtons.add(btn)
        }
        // Strict cyclic focus trap inside the horizontal dock (never leaks to underlying views)
        pillButtons.forEachIndexed { idx, btn ->
            val prevId = pillButtons[(idx - 1 + pillButtons.size) % pillButtons.size].id
            val nextId = pillButtons[(idx + 1) % pillButtons.size].id
            btn.nextFocusLeftId = prevId
            btn.nextFocusRightId = nextId
            btn.nextFocusUpId = btn.id
            btn.nextFocusDownId = btn.id
        }
        val targetBtn = pillButtons.getOrNull(targetIdx)
        val maxDockW = (context.resources.displayMetrics.widthPixels - dp(context, 48)).coerceAtLeast(dp(context, 320))
        root.addView(hsv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        dialog.setContentView(root)
        dialog.window?.let { win ->
            val params = win.attributes
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            params.y = dp(context, 34)
            params.dimAmount = 0.22f
            root.measure(
                View.MeasureSpec.makeMeasureSpec(maxDockW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            params.width = root.measuredWidth.coerceAtMost(maxDockW)
            win.attributes = params
        }
        if (!safeShow(context, dialog, registerToastOverlay = false)) return
        targetBtn?.post {
            if (dialog.isShowing && targetBtn.isAttachedToWindow) targetBtn.requestFocus()
        }
    }

    /**
     * Non-blocking Apple tvOS frosted right-edge sheet for playback pickers
     * (quality, episodes, subtitle, audio track, sleep timer, more settings).
     * Leaves the left 75% of the playing video 100% bright and unobstructed.
     */
    fun showRightSheet(
        context: Context,
        title: String,
        items: List<String>,
        initialSelectedIndex: Int = 0,
        subtitle: String = "",
        onItemRemove: ((Int) -> Unit)? = null,
        onDismiss: (() -> Unit)? = null,
        onSelect: (Int) -> Unit
    ) {
        if (items.isEmpty()) return
        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(context, 18), dp(context, 20), dp(context, 18), dp(context, 20))
        }
        val titleTv = TextView(context).apply {
            text = title
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(dp(context, 6), 0, dp(context, 6), dp(context, 14))
        }
        root.addView(titleTv)
        if (subtitle.isNotBlank()) {
            val subTv = TextView(context).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(Color.parseColor("#8E8E93"))
                setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 10))
            }
            root.addView(subTv)
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
        }
        val listLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val targetIdx = initialSelectedIndex.coerceIn(0, items.lastIndex)
        var targetBtn: Button? = null
        items.forEachIndexed { idx, label ->
            val btn = Button(context).apply {
                id = android.view.View.generateViewId()
                text = label
                isAllCaps = false
                textSize = 13.5f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(ContextCompat.getColorStateList(context, R.color.setting_row_text_color))
                setBackgroundResource(R.drawable.setting_row_bg)
                setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10))
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onSelect(idx)
                }
                if (onItemRemove != null) {
                    setOnLongClickListener {
                        dialog.dismiss()
                        onItemRemove(idx)
                        true
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN &&
                            (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_DEL)
                        ) {
                            dialog.dismiss()
                            onItemRemove(idx)
                            true
                        } else {
                            false
                        }
                    }
                }
            }
            if (idx == 0) btn.nextFocusUpId = btn.id
            if (idx == items.lastIndex) btn.nextFocusDownId = btn.id
            if (idx == targetIdx) targetBtn = btn
            listLayout.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(context, 6)
                }
            )
        }
        scroll.addView(listLayout)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(root)
        dialog.window?.let { win ->
            win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val params = win.attributes
            params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
            params.width = dp(context, 332)
            params.height = (context.resources.displayMetrics.heightPixels - dp(context, 40)).coerceAtLeast(dp(context, 360))
            params.x = dp(context, 16)
            win.attributes = params
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                dialog.dismiss()
                return@setOnKeyListener true
            }
            false
        }
        if (!safeShow(context, dialog, onDismiss = onDismiss, registerToastOverlay = false)) return
        targetBtn?.let { btn ->
            btn.post {
                if (!dialog.isShowing || !btn.isAttachedToWindow) return@post
                btn.requestFocus()
                btn.parent?.requestChildFocus(btn, btn)
            }
        }
    }

    /**
     * Inline floating horizontal speed capsule docked above the player progress bar.
     * Supports Left/Right D-pad glide with zero center video obstruction.
     */
    fun showSpeedCapsule(
        context: Context,
        speeds: List<Float>,
        initialSelectedIndex: Int = 2,
        anchorView: View? = null,
        onDismiss: (() -> Unit)? = null,
        onSelect: (Int) -> Unit
    ) {
        if (speeds.isEmpty()) return
        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundResource(R.drawable.player_drawer_bg)
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
        }
        val labelTv = TextView(context).apply {
            text = "倍速"
            textSize = 12.5f
            setTextColor(Color.parseColor("#8E8E93"))
            setPadding(dp(context, 4), 0, dp(context, 10), 0)
        }
        root.addView(labelTv)

        val targetIdx = initialSelectedIndex.coerceIn(0, speeds.lastIndex)
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val hsv = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
            addView(btnRow)
        }
        val buttons = mutableListOf<Button>()
        speeds.forEachIndexed { idx, sp ->
            val active = idx == targetIdx
            val btn = Button(context).apply {
                id = android.view.View.generateViewId()
                text = if (active) "✓ ${sp}×" else "${sp}×"
                isSelected = active
                isAllCaps = false
                textSize = 13f
                minWidth = 0
                minimumWidth = 0
                setTextColor(ContextCompat.getColorStateList(context, R.color.pill_text_color))
                setBackgroundResource(R.drawable.btn_focus_bg)
                setPadding(dp(context, 13), 0, dp(context, 13), 0)
                isFocusable = true
                setOnFocusChangeListener { v, hasFocus ->
                    v.animate().cancel()
                    val sc = if (hasFocus) 1.06f else 1.0f
                    v.animate().scaleX(sc).scaleY(sc).setDuration(100L).start()
                    if (hasFocus) {
                        val targetScroll = (v.left - hsv.width / 2 + v.width / 2).coerceAtLeast(0)
                        hsv.smoothScrollTo(targetScroll, 0)
                    }
                }
                setOnClickListener {
                    dialog.dismiss()
                    onSelect(idx)
                }
            }
            btnRow.addView(
                btn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 36)).apply {
                    if (idx < speeds.lastIndex) marginEnd = dp(context, 6)
                }
            )
            buttons.add(btn)
        }
        buttons.forEachIndexed { idx, btn ->
            btn.nextFocusLeftId = buttons[(idx - 1 + buttons.size) % buttons.size].id
            btn.nextFocusRightId = buttons[(idx + 1) % buttons.size].id
            btn.nextFocusUpId = btn.id
            btn.nextFocusDownId = btn.id
        }
        root.addView(hsv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        dialog.setContentView(root)
        dialog.window?.let { win ->
            win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val params = win.attributes
            val screenW = context.resources.displayMetrics.widthPixels
            val margin = dp(context, 16)
            val maxPopW = (screenW - margin * 2).coerceAtLeast(dp(context, 300))
            root.measure(
                View.MeasureSpec.makeMeasureSpec(maxPopW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val popW = root.measuredWidth.coerceAtMost(maxPopW)
            val popH = root.measuredHeight
            params.width = popW
            if (anchorView != null && anchorView.isAttachedToWindow && anchorView.width > 0) {
                val loc = IntArray(2)
                anchorView.getLocationOnScreen(loc)
                val anchorCenterX = loc[0] + anchorView.width / 2
                val targetX = (anchorCenterX - popW / 2).coerceIn(margin, (screenW - popW - margin).coerceAtLeast(margin))
                val targetY = (loc[1] - popH - dp(context, 10)).coerceAtLeast(margin)
                params.gravity = Gravity.TOP or Gravity.START
                params.x = targetX
                params.y = targetY
            } else {
                params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                params.y = dp(context, 96)
            }
            win.attributes = params
        }
        if (!safeShow(context, dialog, onDismiss, registerToastOverlay = false)) return
        buttons.getOrNull(targetIdx)?.let { btn ->
            btn.post {
                if (dialog.isShowing && btn.isAttachedToWindow) btn.requestFocus()
            }
        }
    }
}
