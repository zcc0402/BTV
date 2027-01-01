package com.bililitetv.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.CircleCropTransformation
import com.bililitetv.BiliApp
import com.bililitetv.R
import com.bililitetv.data.AuthStorage
import com.bililitetv.data.PartitionCatalog
import com.bililitetv.databinding.ActivitySettingsBinding
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.ImageUrlOptimizer
import com.bililitetv.util.LanLogServer
import com.bililitetv.util.UpdateManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Apple tvOS-style Grouped Settings Page:
 * - Left icon rail (播放 / 弹幕 / 界面 / 账号与更新) with 90ms debounce + Commit-on-Right
 * - Right grouped #1C1C1E rounded cards with in-place toggle & value-pill updates (zero flicker / scroll jump).
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        internal fun nextPartitionFocusIndex(editedIndex: Int, action: Int): Int =
            if (action == 1) 0 else editedIndex.coerceAtLeast(0)
    }

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var authStorage: AuthStorage
    private var activeCategory = 0
    private var isRebuildingCategory = false
    private var renderCategorySeq: Long = 0L
    private var categoryFocusJob: Job? = null
    private var activeLogServer: LanLogServer? = null
    private var cookieCheckJob: Job? = null
    private var isClearingCache = false
    private var lastObservedLoginKey = ""
    private var cookieHealthText = "检测中…"
    private var cacheSizeText = "计算中…"

    private val speedPresets = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        lastObservedLoginKey = "${authStorage.isLoggedIn()}|${authStorage.dedeUserId}"
        binding.tvSettingsFooterVer.text = "BTV v${UpdateManager.getCurrentVersionName(this)}"

        setupCategories()
        refreshCookieHealth(interactive = false)
        refreshCacheLabelAsync()
        selectCategory(0, focusRight = false)
        binding.catPlayback.requestFocus()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val cats = listOf(binding.catPlayback, binding.catDanmaku, binding.catAppearance, binding.catAccount)
                val focused = currentFocus
                val inLeftRail = focused != null && cats.any { it === focused }
                if (!inLeftRail) {
                    cats.getOrElse(activeCategory) { binding.catPlayback }.requestFocus()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun setupCategories() {
        val cats = listOf(binding.catPlayback, binding.catDanmaku, binding.catAppearance, binding.catAccount)
        cats.forEachIndexed { idx, view ->
            view.setOnFocusChangeListener { _, hasFocus ->
                if (!isRebuildingCategory && hasFocus && activeCategory != idx) {
                    categoryFocusJob?.cancel()
                    categoryFocusJob = lifecycleScope.launch {
                        delay(90L)
                        if (view.hasFocus() && activeCategory != idx) {
                            selectCategory(idx, focusRight = false)
                        }
                    }
                }
            }
            view.setOnClickListener {
                categoryFocusJob?.cancel()
                selectCategory(idx, focusRight = true)
            }
        }
    }

    private fun selectCategory(idx: Int, focusRight: Boolean) {
        activeCategory = idx
        binding.catPlayback.isSelected = (idx == 0)
        binding.catDanmaku.isSelected = (idx == 1)
        binding.catAppearance.isSelected = (idx == 2)
        binding.catAccount.isSelected = (idx == 3)

        binding.tvSettingsCategoryTitle.text = when (idx) {
            0 -> "播放与画质"
            1 -> "弹幕与空降"
            2 -> "界面与清理"
            else -> "账号与更新"
        }
        renderCategory(focusFirstRow = focusRight)
        binding.scrollSettings.scrollTo(0, 0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val cats = listOf(binding.catPlayback, binding.catDanmaku, binding.catAppearance, binding.catAccount)
            val focused = currentFocus
            val railIdx = cats.indexOfFirst { it === focused }
            val inLeftRail = railIdx >= 0
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && !inLeftRail) {
                val parentRv = focused?.parent as? RecyclerView
                if (parentRv != null && parentRv.getChildAdapterPosition(focused) > 0) {
                    return super.dispatchKeyEvent(event)
                }
                cats.getOrElse(activeCategory) { binding.catPlayback }.requestFocus()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && inLeftRail) {
                // Commit-on-Right: if user pressed Right during the 90ms debounce window, switch immediately
                categoryFocusJob?.cancel()
                if (activeCategory != railIdx) {
                    selectCategory(railIdx, focusRight = true)
                    return true
                }
                val firstRight = findFirstFocusableIn(binding.layoutSettingsContainer)
                if (firstRight != null) {
                    firstRight.requestFocus()
                    return true
                }
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focused === binding.catPlayback) return true
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && focused === binding.catAccount) return true
        if (!inLeftRail && focused != null &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            val dir = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
            val next = focused.focusSearch(dir)
            if (next == null || next in cats) return true
        }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun findFirstFocusableIn(root: View): View? {
        if (root.visibility != View.VISIBLE) return null
        if (root.isFocusable) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findFirstFocusableIn(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun updateValuePillInPlace(tagKey: String, valueText: String) {
        val row = binding.layoutSettingsContainer.findViewWithTag<View>(tagKey) ?: return
        val pill = row.findViewWithTag<TextView>("value_pill") ?: return
        pill.text = "$valueText ›"
    }

    private fun renderCategory(focusFirstRow: Boolean = false, keepFocusTag: String? = null) {
        val myRenderSeq = ++renderCategorySeq
        isRebuildingCategory = true
        val savedScrollY = if (keepFocusTag != null) binding.scrollSettings.scrollY else 0
        val container = binding.layoutSettingsContainer
        container.removeAllViews()
        var firstFocusable: View? = null
        var restoreFocusable: View? = null

        fun addSection(title: String, block: LinearLayout.() -> Unit) {
            val header = TextView(this).apply {
                text = title
                textSize = 12.5f
                setTextColor(Color.parseColor("#8E8E93"))
                setPadding(dp(12), dp(6), dp(12), dp(8))
            }
            container.addView(header)

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.settings_card_bg)
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            card.block()
            container.addView(
                card,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(18)
                }
            )
        }

        fun LinearLayout.addDivider() {
            if (childCount > 0) {
                val div = View(this@SettingsActivity).apply {
                    setBackgroundColor(Color.parseColor("#14FFFFFF"))
                }
                addView(
                    div,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(14)
                        marginEnd = dp(14)
                    }
                )
            }
        }

        fun LinearLayout.addToggleRow(
            tagKey: String,
            title: String,
            subtitle: String = "",
            checked: Boolean,
            onToggle: () -> Unit
        ) {
            addDivider()
            val switchView = buildIosSwitch(checked)
            val row = buildBaseRow(tagKey, title, subtitle) {
                onToggle()
                applyIosSwitchState(switchView, !switchView.isActivated)
            }
            row.addView(switchView)
            addView(row)
            if (firstFocusable == null) firstFocusable = row
            if (keepFocusTag == tagKey) restoreFocusable = row
        }

        fun LinearLayout.addValueRow(
            tagKey: String,
            title: String,
            subtitle: String = "",
            valueText: String,
            onClick: () -> Unit
        ) {
            addDivider()
            val row = buildBaseRow(tagKey, title, subtitle) {
                onClick()
            }
            val pill = TextView(this@SettingsActivity).apply {
                text = "$valueText ›"
                textSize = 13f
                setTextColor(Color.parseColor("#D1D1D6"))
                setPadding(dp(12), dp(5), dp(12), dp(5))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18FFFFFF"))
                    cornerRadius = dp(8).toFloat()
                }
                tag = "value_pill"
            }
            row.addView(pill)
            addView(row)
            if (firstFocusable == null) firstFocusable = row
            if (keepFocusTag == tagKey) restoreFocusable = row
        }

        when (activeCategory) {
            0 -> {
                addSection("画质与音频") {
                    addValueRow("quality", "默认画质", valueText = authStorage.preferredQualityLabel()) {
                        authStorage.cyclePreferredQuality()
                        updateValuePillInPlace("quality", authStorage.preferredQualityLabel())
                    }
                    addValueRow("codec", "硬解编码", valueText = authStorage.preferredCodecLabel()) {
                        authStorage.cyclePreferredCodec()
                        updateValuePillInPlace("codec", authStorage.preferredCodecLabel())
                    }
                    addToggleRow(
                        "dolby",
                        "杜比 / Hi-Res 音轨",
                        subtitle = "关闭则仅输出标准立体声 AAC",
                        checked = authStorage.preferDolbyAudio
                    ) { authStorage.preferDolbyAudio = !authStorage.preferDolbyAudio }
                }

                addSection("倍速与进度") {
                    addValueRow(
                        "speed",
                        "默认播放倍速",
                        subtitle = "点击在右侧抽屉选择默认倍速",
                        valueText = "${authStorage.lastPlaybackSpeed}×"
                    ) {
                        val initIdx = speedPresets.indexOfFirst { kotlin.math.abs(it - authStorage.lastPlaybackSpeed) < 0.05f }
                            .takeIf { it >= 0 } ?: 2
                        val speedLabels = speedPresets.map { s ->
                            val mark = if (kotlin.math.abs(s - authStorage.lastPlaybackSpeed) < 0.05f) "✓ " else "   "
                            "${mark}${s}×"
                        }
                        TvDarkModal.showRightSheet(
                            context = this@SettingsActivity,
                            title = "默认播放倍速",
                            subtitle = "按确定切换 · 按左键返回",
                            items = speedLabels,
                            initialSelectedIndex = initIdx
                        ) { idx ->
                            authStorage.lastPlaybackSpeed = speedPresets[idx]
                            authStorage.rememberPlaybackSpeed = true
                            updateValuePillInPlace("speed", "${authStorage.lastPlaybackSpeed}×")
                            val remRow = binding.layoutSettingsContainer.findViewWithTag<ViewGroup>("remember_speed")
                            val sw = remRow?.findViewWithTag<FrameLayout>("ios_switch")
                            if (sw != null) applyIosSwitchState(sw, true)
                        }
                    }
                    addToggleRow(
                        "remember_speed",
                        "记住上次倍速",
                        checked = authStorage.rememberPlaybackSpeed
                    ) { authStorage.rememberPlaybackSpeed = !authStorage.rememberPlaybackSpeed }
                    addValueRow("seek_step", "快进步长", valueText = "${authStorage.seekStepSec} 秒") {
                        authStorage.cycleSeekStepSec()
                        updateValuePillInPlace("seek_step", "${authStorage.seekStepSec} 秒")
                    }
                    addValueRow("play_end", "播完后", valueText = authStorage.playEndModeLabel()) {
                        authStorage.cyclePlayEndMode()
                        updateValuePillInPlace("play_end", authStorage.playEndModeLabel())
                    }
                }

                addSection("交互与字幕") {
                    addToggleRow(
                        "direct_play",
                        "点击卡片直接播放",
                        subtitle = "长按 OK 进入详情页",
                        checked = authStorage.directPlayOnClick
                    ) { authStorage.directPlayOnClick = !authStorage.directPlayOnClick }
                    addToggleRow(
                        "up_next",
                        "连播倒计时浮窗",
                        checked = authStorage.upNextCountdownEnabled
                    ) { authStorage.upNextCountdownEnabled = !authStorage.upNextCountdownEnabled }
                    addToggleRow(
                        "online_watch",
                        "显示在看人数",
                        checked = authStorage.showOnlineWatchingEnabled
                    ) { authStorage.showOnlineWatchingEnabled = !authStorage.showOnlineWatchingEnabled }
                    addToggleRow(
                        "chapter",
                        "进度条章节节点",
                        checked = authStorage.showChapterMarkersEnabled
                    ) { authStorage.showChapterMarkersEnabled = !authStorage.showChapterMarkersEnabled }
                    addToggleRow(
                        "mini_bar",
                        "底部极细进度条",
                        checked = authStorage.miniProgressBarEnabled
                    ) { authStorage.miniProgressBarEnabled = !authStorage.miniProgressBarEnabled }
                    addToggleRow(
                        "confirm_back_exit",
                        "返回键二次确认退出",
                        checked = authStorage.confirmBackToExit
                    ) { authStorage.confirmBackToExit = !authStorage.confirmBackToExit }
                    addValueRow("sub_auto", "CC / AI 字幕", valueText = authStorage.subtitleAutoModeLabel()) {
                        authStorage.cycleSubtitleAutoMode()
                        updateValuePillInPlace("sub_auto", authStorage.subtitleAutoModeLabel())
                    }
                    addValueRow("sub_size", "字幕字号", valueText = "${authStorage.subtitleTextSizeSp.toInt()} sp") {
                        authStorage.cycleSubtitleTextSizeSp()
                        updateValuePillInPlace("sub_size", "${authStorage.subtitleTextSizeSp.toInt()} sp")
                    }
                    addValueRow("ip_pref", "网络 IP 偏好", valueText = authStorage.ipPreferenceLabel()) {
                        authStorage.cycleIpPreference()
                        updateValuePillInPlace("ip_pref", authStorage.ipPreferenceLabel())
                    }
                }
            }

            1 -> {
                addSection("基础开关") {
                    addToggleRow(
                        "danmaku",
                        "显示弹幕",
                        checked = authStorage.danmakuEnabled
                    ) { authStorage.danmakuEnabled = !authStorage.danmakuEnabled }
                    addToggleRow(
                        "sponsor",
                        "空降助手",
                        subtitle = "自动跳过植入广告与片头片尾",
                        checked = authStorage.sponsorBlockEnabled
                    ) { authStorage.sponsorBlockEnabled = !authStorage.sponsorBlockEnabled }
                }

                addSection("样式调节") {
                    addValueRow("dm_size", "弹幕字号", valueText = "${authStorage.danmakuTextSizeSp.toInt()} sp") {
                        authStorage.danmakuTextSizeSp = when (authStorage.danmakuTextSizeSp.toInt()) {
                            18 -> 20f; 20 -> 24f; 24 -> 28f; else -> 18f
                        }
                        updateValuePillInPlace("dm_size", "${authStorage.danmakuTextSizeSp.toInt()} sp")
                    }
                    addValueRow("dm_alpha", "不透明度", valueText = "${(authStorage.danmakuAlpha * 100).toInt()}%") {
                        authStorage.danmakuAlpha = when {
                            authStorage.danmakuAlpha < 0.65f -> 0.85f
                            authStorage.danmakuAlpha < 0.95f -> 1.0f
                            else -> 0.55f
                        }
                        updateValuePillInPlace("dm_alpha", "${(authStorage.danmakuAlpha * 100).toInt()}%")
                    }
                    addValueRow("dm_area", "显示区域", valueText = "前 ${(authStorage.danmakuAreaRatio * 100).toInt()}% 屏") {
                        authStorage.danmakuAreaRatio = when {
                            authStorage.danmakuAreaRatio < 0.4f -> 0.5f
                            authStorage.danmakuAreaRatio < 0.7f -> 0.75f
                            authStorage.danmakuAreaRatio < 0.95f -> 1.0f
                            else -> 0.3f
                        }
                        updateValuePillInPlace("dm_area", "前 ${(authStorage.danmakuAreaRatio * 100).toInt()}% 屏")
                    }
                    fun currentSpeedText(): String = when {
                        authStorage.danmakuSpeedFactor < 0.85f -> "慢速"
                        authStorage.danmakuSpeedFactor < 1.15f -> "标准"
                        authStorage.danmakuSpeedFactor < 1.45f -> "较快"
                        else -> "极速"
                    }
                    addValueRow("dm_speed", "滚动速度", valueText = currentSpeedText()) {
                        authStorage.danmakuSpeedFactor = when {
                            authStorage.danmakuSpeedFactor < 0.85f -> 1.0f
                            authStorage.danmakuSpeedFactor < 1.15f -> 1.3f
                            authStorage.danmakuSpeedFactor < 1.45f -> 1.6f
                            else -> 0.7f
                        }
                        updateValuePillInPlace("dm_speed", currentSpeedText())
                    }
                    fun currentDensityText(): String = when (authStorage.danmakuMaxCount) {
                        15 -> "稀疏 (15)"; 30 -> "适中 (30)"; 45 -> "标准 (45)"; else -> "密集 (80)"
                    }
                    addValueRow("dm_density", "同屏密度", valueText = currentDensityText()) {
                        authStorage.danmakuMaxCount = when (authStorage.danmakuMaxCount) {
                            15 -> 30; 30 -> 45; 45 -> 80; else -> 15
                        }
                        updateValuePillInPlace("dm_density", currentDensityText())
                    }
                    fun currentStrokeText(): String = when {
                        authStorage.danmakuStrokeWidth < 2.2f -> "细"; authStorage.danmakuStrokeWidth < 3.8f -> "标准"; else -> "粗"
                    }
                    addValueRow("dm_stroke", "描边粗细", valueText = currentStrokeText()) {
                        authStorage.danmakuStrokeWidth = when {
                            authStorage.danmakuStrokeWidth < 2.2f -> 3.0f
                            authStorage.danmakuStrokeWidth < 3.8f -> 4.5f
                            else -> 1.5f
                        }
                        updateValuePillInPlace("dm_stroke", currentStrokeText())
                    }
                    addToggleRow("dm_bold", "字体加粗", checked = authStorage.danmakuBold) {
                        authStorage.danmakuBold = !authStorage.danmakuBold
                    }
                    fun currentSpacingText(): String = when {
                        authStorage.danmakuLineSpacing < 1.24f -> "紧凑"; authStorage.danmakuLineSpacing < 1.44f -> "标准"; else -> "宽松"
                    }
                    addValueRow("dm_spacing", "行间距", valueText = currentSpacingText()) {
                        authStorage.danmakuLineSpacing = when {
                            authStorage.danmakuLineSpacing < 1.24f -> 1.32f
                            authStorage.danmakuLineSpacing < 1.44f -> 1.55f
                            else -> 1.15f
                        }
                        updateValuePillInPlace("dm_spacing", currentSpacingText())
                    }
                }

                addSection("屏蔽过滤") {
                    addToggleRow("dm_top", "屏蔽顶部弹幕", checked = authStorage.danmakuBlockTop) {
                        authStorage.danmakuBlockTop = !authStorage.danmakuBlockTop
                    }
                    addToggleRow("dm_bot", "屏蔽底部弹幕", checked = authStorage.danmakuBlockBottom) {
                        authStorage.danmakuBlockBottom = !authStorage.danmakuBlockBottom
                    }
                    addToggleRow("dm_scroll", "屏蔽滚动弹幕", checked = authStorage.danmakuBlockScroll) {
                        authStorage.danmakuBlockScroll = !authStorage.danmakuBlockScroll
                    }
                    addToggleRow("dm_color", "屏蔽彩色弹幕", checked = authStorage.danmakuBlockColorful) {
                        authStorage.danmakuBlockColorful = !authStorage.danmakuBlockColorful
                    }
                    addToggleRow("dm_merge", "合并重复刷屏", checked = authStorage.danmakuMergeRepeat) {
                        authStorage.danmakuMergeRepeat = !authStorage.danmakuMergeRepeat
                    }
                    addToggleRow("dm_cloud", "同步 B 站云端屏蔽", checked = authStorage.danmakuCloudBlockEnabled) {
                        authStorage.danmakuCloudBlockEnabled = !authStorage.danmakuCloudBlockEnabled
                    }
                    val kwCount = authStorage.getBlockedKeywordList().size
                    addValueRow(
                        "dm_kw",
                        "本地屏蔽词",
                        valueText = if (kwCount == 0) "未设置" else "$kwCount 个词"
                    ) {
                        TvDarkModal.showTextInput(
                            context = this@SettingsActivity,
                            title = "本地弹幕屏蔽词",
                            initialText = authStorage.danmakuBlockKeywords,
                            hint = "多个词用逗号分隔，例如：剧透,引战",
                            confirmLabel = "保存"
                        ) { keywords ->
                            authStorage.danmakuBlockKeywords = keywords
                            val nextCnt = authStorage.getBlockedKeywordList().size
                            updateValuePillInPlace("dm_kw", if (nextCnt == 0) "未设置" else "$nextCnt 个词")
                        }
                    }
                }
            }

            2 -> {
                addSection("大屏视觉") {
                    addValueRow("theme", "背景主题", valueText = authStorage.homeThemeLabel()) {
                        authStorage.cycleHomeThemeMode()
                        updateValuePillInPlace("theme", authStorage.homeThemeLabel())
                    }
                    addToggleRow("hover", "悬停动态预览", checked = authStorage.hoverPreviewEnabled) {
                        authStorage.hoverPreviewEnabled = !authStorage.hoverPreviewEnabled
                    }
                    addToggleRow("ambient", "动态背景流光", checked = authStorage.ambientBackdropEnabled) {
                        authStorage.ambientBackdropEnabled = !authStorage.ambientBackdropEnabled
                    }
                    addToggleRow("blur", "毛玻璃模糊效果", checked = authStorage.blurEffectEnabled) {
                        authStorage.blurEffectEnabled = !authStorage.blurEffectEnabled
                    }
                    addToggleRow("clock", "右上角时钟", checked = authStorage.showClockEnabled) {
                        authStorage.showClockEnabled = !authStorage.showClockEnabled
                    }
                    addToggleRow("overscan", "电视安全边距", subtitle = "防止老电视边缘画面被裁切", checked = authStorage.overscanSafeMarginEnabled) {
                        authStorage.overscanSafeMarginEnabled = !authStorage.overscanSafeMarginEnabled
                    }
                    addToggleRow("large_font", "客厅大字 3 列模式", subtitle = "首页/搜索/空间切换为大卡片 3 列并放大标题字号", checked = authStorage.largeFontModeEnabled) {
                        authStorage.largeFontModeEnabled = !authStorage.largeFontModeEnabled
                    }
                    addValueRow("remote_guide", "遥控器快捷键速查卡", subtitle = "查看点播、直播、首页全部高频快捷键", valueText = "查看") {
                        TvDarkModal.showMessage(
                            context = this@SettingsActivity,
                            title = "遥控器快捷键速查卡",
                            message = """【点播播放器】
• 确定键短按：暂停 / 继续播放
• 确定键长按：临时 2×/3× 倍速快放（松开自动恢复）
• 左 / 右键：防抖缩略图快退 / 快进（长按自动加速）
• 上 / 下键：统一呼出完整播控层（顶部标题 + 底部进度条）；再按下键进快捷栏与相关推荐，按上键或返回键一键收起
• 快捷提示期按上键：撤销空降跳过 / 续播 6 秒内一键从头播放
• 菜单键：右侧直接调节设置抽屉（左右键直调参数）
• 待播队列：在队列项按菜单键或长按可移出不想看的待播视频

【直播间】
• 右键：呼出侧边直播间换台抽屉（适配小米极简遥控器）
• 频道加减 / 上下曲键：原地切换相邻直播间
• 确定键：暂停 / 回到最新直播画面
• 菜单键：切换画质、弹幕、线路、定时关闭与关注主播

【首页与搜索】
• 推荐页按菜单键：强制换一批全新推荐流
• 卡片长按确定键：不感兴趣 / 稍后再看 / 进入详情页
• 搜片页点「手机输入」：扫码支持直接粘贴 B站链接、BV 号或直播间秒推播放"""
                        )
                    }
                    addValueRow("sidebar_alpha", "评论侧栏透明度", valueText = "${(authStorage.playerSidebarAlpha * 100).toInt()}%") {
                        authStorage.playerSidebarAlpha = when {
                            authStorage.playerSidebarAlpha < 0.7f -> 0.85f
                            authStorage.playerSidebarAlpha < 0.92f -> 0.96f
                            else -> 0.65f
                        }
                        updateValuePillInPlace("sidebar_alpha", "${(authStorage.playerSidebarAlpha * 100).toInt()}%")
                    }
                }

                addSection("首页与清理") {
                    addToggleRow("auto_ref", "切回推荐自动刷新", checked = authStorage.autoRefreshRecommendOnSwitch) {
                        authStorage.autoRefreshRecommendOnSwitch = !authStorage.autoRefreshRecommendOnSwitch
                    }
                    addValueRow("parts", "发现页分区管理", valueText = "编辑") { showDiscoverPartitionsManager() }
                    val tfCount = authStorage.getBlockedTitleKeywordList().size
                    addValueRow("title_filter", "推荐标题屏蔽词", valueText = if (tfCount == 0) "未设置" else "$tfCount 个") {
                        showTitleFilterManager()
                    }
                    val dislikedCount = authStorage.getDislikedBvids().size + authStorage.getBlockedUpMids().size
                    addValueRow("clear_dislike", "清空不感兴趣与屏蔽 UP", valueText = if (dislikedCount == 0) "已清空" else "$dislikedCount 项") {
                        authStorage.clearNegativeFeedback()
                        BiliApp.recommendEngine.clearSeenSession()
                        updateValuePillInPlace("clear_dislike", "已清空")
                        TvToast.show(this@SettingsActivity, "已清空不感兴趣与屏蔽 UP 列表")
                    }
                    addValueRow("cache", "图片与播放缓存", valueText = cacheSizeText) {
                        clearImageCachesAsync()
                    }
                }
            }

            else -> {
                // Logged-in User Profile Card with Real Circular Avatar
                val profileCard = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.settings_card_bg)
                    setPadding(dp(18), dp(16), dp(18), dp(16))
                }
                val avatarWrap = FrameLayout(this).apply {
                    setBackgroundResource(R.drawable.apple_avatar_circle)
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                }
                val avatarInit = TextView(this).apply {
                    text = authStorage.userName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "B"
                    gravity = Gravity.CENTER
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                val avatarImg = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(v: View, outline: android.graphics.Outline) {
                            outline.setOval(0, 0, v.width, v.height)
                        }
                    }
                    clipToOutline = true
                }
                avatarWrap.addView(avatarInit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                avatarWrap.addView(avatarImg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                if (authStorage.userFace.isNotBlank()) {
                    avatarImg.load(ImageUrlOptimizer.forAvatar(authStorage.userFace)) {
                        size(120, 120)
                        crossfade(false)
                        allowRgb565(true)
                    }
                }
                profileCard.addView(avatarWrap, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) })

                val nameCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val nameTv = TextView(this).apply {
                    text = if (authStorage.isLoggedIn()) authStorage.userName.ifBlank { "已登录账号" } else "未登录"
                    textSize = 16f
                    setTextColor(if (authStorage.userIsVip) Color.parseColor("#22D3EE") else Color.WHITE)
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                val subTv = TextView(this).apply {
                    text = if (authStorage.isLoggedIn()) {
                        val vipTag = if (authStorage.userIsVip) "大会员 · " else ""
                        "${vipTag}UID ${authStorage.dedeUserId}"
                    } else "扫码登录以解锁 4K HDR、动态与收藏"
                    textSize = 12f
                    setTextColor(Color.parseColor("#8E8E93"))
                    setPadding(0, dp(2), 0, 0)
                }
                nameCol.addView(nameTv)
                nameCol.addView(subTv)
                profileCard.addView(nameCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                container.addView(
                    profileCard,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(18)
                    }
                )

                // Saved accounts horizontal switcher
                val accounts = authStorage.getSavedAccounts()
                if (accounts.isNotEmpty()) {
                    val accHeader = TextView(this).apply {
                        text = "快捷切换账号"
                        textSize = 12.5f
                        setTextColor(Color.parseColor("#8E8E93"))
                        setPadding(dp(12), dp(2), dp(12), dp(8))
                    }
                    container.addView(accHeader)
                    val rvAcc = RecyclerView(this).apply {
                        layoutManager = LinearLayoutManager(this@SettingsActivity, LinearLayoutManager.HORIZONTAL, false)
                        val accAdapter = ChipAdapter { idx, _ ->
                            val acc = accounts.getOrNull(idx) ?: return@ChipAdapter
                            authStorage.switchAccount(acc)
                            TvToast.show(this@SettingsActivity, "已切换账号: ${acc.uname}")
                            setResult(RESULT_OK)
                            lifecycleScope.launch {
                                runCatching { BiliApp.biliApi.refreshUserProfile() }
                                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                                if (!isFinishing && !isDestroyed && activeCategory == 3) {
                                    renderCategory(focusFirstRow = true)
                                }
                            }
                        }
                        adapter = accAdapter
                        val curIdx = accounts.indexOfFirst { it.uid == authStorage.dedeUserId }
                        accAdapter.submit(accounts.map { "${it.uname} (${it.uid.takeLast(4)})" }, curIdx)
                    }
                    container.addView(
                        rvAcc,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { bottomMargin = dp(16) }
                    )
                }

                addSection("账号与安全") {
                    addValueRow("cookie", "登录凭证检测", valueText = cookieHealthText) {
                        refreshCookieHealth(interactive = true)
                    }
                    addValueRow("logs", "局域网诊断日志", valueText = "扫码查看") {
                        openDiagnosticLogs()
                    }
                    addValueRow("voice_mic_probe", "语音拾音测试 (Phase 0)", valueText = "进入诊断") {
                        startActivity(Intent(this@SettingsActivity, VoiceMicTestActivity::class.java))
                    }
                }

                addSection("软件更新") {
                    addToggleRow(
                        "auto_update",
                        "启动时自动探测新版本",
                        subtitle = "后台探测更新包可用后自动弹窗确认（默认开启）",
                        checked = authStorage.autoCheckUpdateEnabled
                    ) {
                        authStorage.autoCheckUpdateEnabled = !authStorage.autoCheckUpdateEnabled
                        if (authStorage.autoCheckUpdateEnabled) authStorage.skippedUpdateVersion = ""
                    }
                    addValueRow(
                        "update",
                        "立即检查更新",
                        subtitle = "并发探活最优线路 + 固定进度条 + APK 校验",
                        valueText = "v${UpdateManager.getCurrentVersionName(this@SettingsActivity)}"
                    ) {
                        checkForUpdateInteractive()
                    }
                    addValueRow("repo", "更新源仓库", valueText = authStorage.githubRepo) {
                        TvDarkModal.showTextInput(
                            context = this@SettingsActivity,
                            title = "设置自动更新 GitHub 仓库",
                            initialText = authStorage.githubRepo,
                            hint = "格式：你的用户名/仓库名，例如 zcc0402/BTV",
                            confirmLabel = "保存"
                        ) { repo ->
                            authStorage.githubRepo = repo
                            updateValuePillInPlace("repo", authStorage.githubRepo)
                        }
                    }
                }
            }
        }

        val target = restoreFocusable ?: if (focusFirstRow) firstFocusable else null
        if (target != null) {
            target.requestFocus()
            container.post {
                if (myRenderSeq != renderCategorySeq) return@post
                isRebuildingCategory = false
                if (isFinishing || isDestroyed || !target.isAttachedToWindow) return@post
                if (keepFocusTag != null && savedScrollY > 0) {
                    binding.scrollSettings.scrollTo(0, savedScrollY)
                }
                if (!target.hasFocus()) target.requestFocus()
            }
        } else {
            isRebuildingCategory = false
        }
    }

    private fun buildBaseRow(
        tagKey: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.settings_row_bg)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            isFocusable = true
            isClickable = true
            tag = tagKey
        }
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(this).apply {
            text = title
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        textCol.addView(titleTv)
        var subTv: TextView? = null
        if (subtitle.isNotBlank()) {
            subTv = TextView(this).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(Color.parseColor("#8E8E93"))
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(subTv)
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })

        row.setOnFocusChangeListener { v, hasFocus ->
            titleTv.setTextColor(if (hasFocus) Color.BLACK else Color.WHITE)
            subTv?.setTextColor(if (hasFocus) Color.parseColor("#48484A") else Color.parseColor("#8E8E93"))
            val pill = v.findViewWithTag<TextView>("value_pill")
            if (pill != null) {
                pill.setTextColor(if (hasFocus) Color.BLACK else Color.parseColor("#D1D1D6"))
                (pill.background as? GradientDrawable)?.setColor(
                    if (hasFocus) Color.parseColor("#1A000000") else Color.parseColor("#18FFFFFF")
                )
            }
        }
        row.setOnClickListener { onClick() }
        return row
    }

    private fun buildIosSwitch(checked: Boolean): FrameLayout {
        val track = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(26))
            background = GradientDrawable().apply {
                setColor(if (checked) Color.parseColor("#FF22D3EE") else Color.parseColor("#FF3A3A3C"))
                cornerRadius = dp(13).toFloat()
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            isActivated = checked
            tag = "ios_switch"
        }
        val thumb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).apply {
                gravity = if (checked) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
            }
        }
        track.addView(thumb)
        return track
    }

    private fun applyIosSwitchState(track: FrameLayout, checked: Boolean) {
        track.isActivated = checked
        (track.background as? GradientDrawable)?.setColor(
            if (checked) Color.parseColor("#FF22D3EE") else Color.parseColor("#FF3A3A3C")
        )
        val thumb = track.getChildAt(0) ?: return
        val lp = thumb.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.gravity = if (checked) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
        thumb.layoutParams = lp
    }

    private fun refreshCookieHealth(interactive: Boolean) {
        if (!authStorage.isLoggedIn()) {
            cookieHealthText = "未登录"
            if (activeCategory == 3) updateValuePillInPlace("cookie", cookieHealthText)
            if (interactive) startActivity(Intent(this, LoginActivity::class.java))
            return
        }
        cookieHealthText = "检测中…"
        if (activeCategory == 3) updateValuePillInPlace("cookie", cookieHealthText)
        cookieCheckJob?.cancel()
        cookieCheckJob = lifecycleScope.launch {
            val st = try {
                BiliApp.biliApi.checkCookieStatus()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (!isFinishing && !isDestroyed) {
                    cookieHealthText = "检测失败"
                    if (activeCategory == 3) updateValuePillInPlace("cookie", cookieHealthText)
                    if (interactive) TvToast.show(this@SettingsActivity, "凭证检测失败，请稍后重试")
                }
                return@launch
            }
            if (isFinishing || isDestroyed) return@launch
            cookieHealthText = when {
                !st.loggedIn -> "已失效"
                st.needsRefresh -> "有效（建议刷新）"
                else -> "正常"
            }
            if (activeCategory == 3) updateValuePillInPlace("cookie", cookieHealthText)
            if (interactive) {
                if (!st.loggedIn) {
                    TvToast.show(this@SettingsActivity, st.message, 3600L)
                    startActivity(Intent(this@SettingsActivity, LoginActivity::class.java))
                } else if (st.needsRefresh) {
                    TvToast.show(this@SettingsActivity, st.message, 3600L)
                } else {
                    TvToast.show(this@SettingsActivity, "Cookie 登录态健康，无需续期")
                }
            }
        }
    }

    private var manualUpdateJob: kotlinx.coroutines.Job? = null

    private fun checkForUpdateInteractive() {
        if (manualUpdateJob?.isActive == true) {
            TvToast.show(this, "正在检查更新，请稍候…")
            return
        }
        val repo = authStorage.githubRepo.trim()
        if (repo.isBlank()) {
            TvToast.show(this, "请先设置 GitHub 更新仓库")
            return
        }
        TvToast.show(this, "正在检查新版本…")
        manualUpdateJob = lifecycleScope.launch {
            val result = UpdateManager.checkLatestReleaseResult(this@SettingsActivity, repo)
            if (isFinishing || isDestroyed) return@launch
            result.onSuccess { info ->
                if (info == null) {
                    TvToast.show(
                        this@SettingsActivity,
                        "当前已是最新版本 v${UpdateManager.getCurrentVersionName(this@SettingsActivity)}"
                    )
                } else {
                    UpdateProgressDialog.show(this@SettingsActivity, info, isAutoPrompt = false)
                }
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) throw err
                val msg = if (err is java.net.SocketTimeoutException) {
                    "检查更新超时，请检查电视网络连接"
                } else {
                    "检查更新失败：${err.message ?: "网络异常"}"
                }
                TvToast.show(this@SettingsActivity, msg, 3200L)
            }
        }
    }

    private fun refreshCacheLabelAsync() {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) { dirSizeBytes(cacheDir) }
            if (isFinishing || isDestroyed) return@launch
            cacheSizeText = formatBytes(bytes)
            if (activeCategory == 2) updateValuePillInPlace("cache", cacheSizeText)
        }
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun clearImageCachesAsync() {
        if (isClearingCache) {
            TvToast.show(this, "正在清理缓存，请稍候…")
            return
        }
        isClearingCache = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        coil.Coil.imageLoader(this@SettingsActivity).memoryCache?.clear()
                        coil.Coil.imageLoader(this@SettingsActivity).diskCache?.clear()
                    }
                    cacheDir.listFiles()?.forEach { f ->
                        if (f.name != "updates") runCatching { f.deleteRecursively() }
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                TvToast.show(this@SettingsActivity, "已清理图片与播放缓存")
                refreshCacheLabelAsync()
            } finally {
                isClearingCache = false
            }
        }
    }

    private var diagOpenJob: Job? = null

    private data class DiagPayload(
        val logText: String,
        val url: String?,
        val qrBitmap: Bitmap?,
        val server: LanLogServer
    )

    private fun openDiagnosticLogs() {
        diagOpenJob?.cancel()
        activeLogServer?.stop()
        activeLogServer = null
        diagOpenJob = lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val digest = CrashLogger.buildDigest(8_000)
                val server = LanLogServer()
                try {
                    val startedUrl = server.start()
                    val bmp = if (startedUrl != null) generateQrBitmap(startedUrl, 260) else null
                    DiagPayload(digest, startedUrl, bmp, server)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    runCatching { server.stop() }
                    throw ce
                }
            }
            if (isFinishing || isDestroyed) {
                runCatching { payload.server.stop() }
                return@launch
            }
            activeLogServer?.stop()
            activeLogServer = payload.server
            val sub = if (payload.url != null) "同一 Wi-Fi 下手机扫码一键复制摘要 / 下载日志：${payload.url}" else "局域网服务未启动，以下为精简诊断摘要"
            TvDarkModal.showQrDiagnostic(
                context = this@SettingsActivity,
                title = "诊断日志（手机扫码查看）",
                subtitle = sub,
                qrBitmap = payload.qrBitmap,
                logText = payload.logText,
                onClear = {
                    CrashLogger.clear()
                    TvToast.show(this@SettingsActivity, "已清空诊断日志")
                },
                onDismiss = {
                    if (activeLogServer === payload.server) {
                        activeLogServer = null
                    }
                    runCatching { payload.server.stop() }
                }
            )
        }
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            val rowOffset = y * sizePx
            for (x in 0 until sizePx) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565).apply {
            setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
        }
    }.getOrNull()

    private fun showDiscoverPartitionsManager(initialSelectedIndex: Int = 0) {
        val all = PartitionCatalog.items
        val items = all.map { p ->
            val state = if (authStorage.isPartitionHidden(p.rid)) "[已隐藏] " else "[显示中] "
            "$state${p.name}"
        } + listOf("恢复默认分区排序")

        TvDarkModal.showRightSheet(
            context = this,
            title = "「发现」页分区管理",
            subtitle = "按确定编辑 · 按左键返回",
            items = items,
            initialSelectedIndex = initialSelectedIndex.coerceIn(0, items.lastIndex)
        ) { which ->
            if (which == all.size) {
                authStorage.resetDiscoverPartitions()
                TvToast.show(this, "已恢复默认分区排序")
                setResult(RESULT_OK)
                return@showRightSheet
            }
            val part = all.getOrNull(which) ?: return@showRightSheet
            val isHidden = authStorage.isPartitionHidden(part.rid)
            val actions = listOf(if (isHidden) "显示此分区" else "隐藏此分区", "置顶到第一位")
            TvDarkModal.showRightSheet(this, "分区 · ${part.name}", actions) { act ->
                when (act) {
                    0 -> authStorage.togglePartitionHidden(part.rid)
                    1 -> authStorage.pinPartitionFirst(part.rid)
                }
                setResult(RESULT_OK)
                TvToast.show(this, "已更新「发现」分区配置")
                showDiscoverPartitionsManager(nextPartitionFocusIndex(which, act))
            }
        }
    }

    private fun showTitleFilterManager() {
        val list = authStorage.getBlockedTitleKeywordList().toMutableList()
        val items = listOf("＋ 添加屏蔽关键词") + list.map { "删除：$it" }
        TvDarkModal.showRightSheet(this, "首页推荐标题关键词屏蔽", items) { which ->
            if (which == 0) {
                TvDarkModal.showTextInput(this, "添加屏蔽词", "", "例如：开箱,测评,标题党", "添加") { word ->
                    word.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }.forEach { w ->
                        authStorage.addBlockedTitleKeyword(w)
                    }
                    val cnt = authStorage.getBlockedTitleKeywordList().size
                    updateValuePillInPlace("title_filter", if (cnt == 0) "未设置" else "$cnt 个")
                    setResult(RESULT_OK)
                }
            } else {
                val removed = list.removeAt(which - 1)
                authStorage.blockedTitleKeywords = list.joinToString(",")
                val cnt = authStorage.getBlockedTitleKeywordList().size
                updateValuePillInPlace("title_filter", if (cnt == 0) "未设置" else "$cnt 个")
                setResult(RESULT_OK)
                TvToast.show(this, "已移除屏蔽词：$removed")
            }
        }
    }

    private fun dirSizeBytes(file: java.io.File?): Long {
        if (file == null || !file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { sum += dirSizeBytes(it) }
        return sum
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format("%.1f MB", mb) else "${bytes / 1024} KB"
    }

    override fun onResume() {
        super.onResume()
        val currentLoginKey = "${authStorage.isLoggedIn()}|${authStorage.dedeUserId}"
        if (currentLoginKey != lastObservedLoginKey) {
            lastObservedLoginKey = currentLoginKey
            setResult(RESULT_OK)
            refreshCookieHealth(interactive = false)
            if (activeCategory == 3) {
                renderCategory(keepFocusTag = "cookie")
            }
        }
    }

    override fun onDestroy() {
        categoryFocusJob?.cancel()
        cookieCheckJob?.cancel()
        manualUpdateJob?.cancel()
        diagOpenJob?.cancel()
        activeLogServer?.stop()
        activeLogServer = null
        super.onDestroy()
    }
}
