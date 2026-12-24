package com.bililitetv.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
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
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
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
        val dialog = createBaseDialog(context)
        val root = createContainer(context, title)

        val targetIdx = initialSelectedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        var targetBtn: Button? = null
        val scroll = ScrollView(context)
        val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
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
                    v.animate().scaleX(if (hasFocus) 1.02f else 1f).scaleY(if (hasFocus) 1.02f else 1f).setDuration(120L).start()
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
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 300)))
        root.alpha = 0f
        root.scaleX = 0.96f
        root.scaleY = 0.96f
        dialog.setContentView(root)
        dialog.show()
        root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        targetBtn?.let { btn ->
            scroll.post {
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
            setTextColor(Color.parseColor("#DCE4F0"))
        }
        scroll.addView(tv)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 250)))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(context, 14), 0, 0)
        }
        if (positiveLabel != null && onPositive != null) {
            val posBtn = makePillButton(context, positiveLabel) {
                dialog.dismiss()
                onPositive()
            }
            row.addView(posBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)).apply {
                marginEnd = dp(context, 10)
            })
        }
        val closeBtn = makePillButton(context, "关闭") { dialog.dismiss() }
        row.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 40)))
        root.addView(row)

        dialog.setContentView(root)
        dialog.show()
        closeBtn.requestFocus()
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
            setTextColor(Color.parseColor("#F5F8FC"))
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
        dialog.show()
        edit.requestFocus()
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
                    setTextColor(Color.parseColor("#F5F8FC"))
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
            setTextColor(Color.parseColor("#DCE4F0"))
        }
        row.addView(subTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row)

        val closeBtn = createActionButton(context, "关闭", true) { dialog.dismiss() }
        root.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 42)))

        dialog.setOnDismissListener { onDismiss() }
        dialog.setContentView(root)
        dialog.show()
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
            setTextColor(Color.parseColor("#9FAEC4"))
        }
        topRow.addView(subTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(topRow)

        val scroll = ScrollView(context).apply {
            isFocusable = true
            isVerticalScrollBarEnabled = true
            setBackgroundResource(R.drawable.setting_row_bg)
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val tv = TextView(context).apply {
            text = logText
            textSize = 11f
            setTextColor(Color.parseColor("#DCE4F0"))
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

        dialog.setOnDismissListener { onDismiss() }
        dialog.setContentView(root)
        dialog.show()
        closeBtn.requestFocus()
    }
}
