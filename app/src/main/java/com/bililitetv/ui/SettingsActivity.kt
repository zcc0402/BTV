package com.bililitetv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.data.PartitionCatalog
import com.bililitetv.databinding.ActivitySettingsBinding
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.LanLogServer
import com.bililitetv.util.UpdateManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var accountAdapter: ChipAdapter
    private var activeCategory = 0
    private var activeLogServer: LanLogServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage
        setupCategories()
        setupActions()
        setupAccounts()

        selectCategory(0, focusRight = false)
        refreshLabels()
        refreshCacheLabelAsync()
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

    private fun setupCategories() {
        val cats = listOf(
            binding.catPlayback,
            binding.catDanmaku,
            binding.catAppearance,
            binding.catAccount
        )
        cats.forEachIndexed { idx, view ->
            view.setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && activeCategory != idx) selectCategory(idx, focusRight = false)
            }
            view.setOnClickListener { selectCategory(idx, focusRight = true) }
        }
    }

    private fun selectCategory(idx: Int, focusRight: Boolean) {
        activeCategory = idx
        binding.catPlayback.isSelected = (idx == 0)
        binding.catDanmaku.isSelected = (idx == 1)
        binding.catAppearance.isSelected = (idx == 2)
        binding.catAccount.isSelected = (idx == 3)

        binding.panelPlayback.visibility = if (idx == 0) View.VISIBLE else View.GONE
        binding.panelDanmaku.visibility = if (idx == 1) View.VISIBLE else View.GONE
        binding.panelAppearance.visibility = if (idx == 2) View.VISIBLE else View.GONE
        binding.panelAccount.visibility = if (idx == 3) View.VISIBLE else View.GONE

        binding.tvSettingsCategoryTitle.text = when (idx) {
            0 -> "播放与画质"
            1 -> "弹幕与空降"
            2 -> "界面与清理"
            else -> "账号与更新"
        }
        binding.scrollSettings.scrollTo(0, 0)

        if (focusRight) {
            when (idx) {
                0 -> binding.btnSettingClickMode.requestFocus()
                1 -> binding.btnSettingSponsor.requestFocus()
                2 -> binding.btnSettingSidebarAlpha.requestFocus()
                else -> binding.btnSettingCookieCheck.requestFocus()
            }
        }
    }

    private fun setupActions() {
        binding.btnSettingClickMode.setOnClickListener {
            authStorage.directPlayOnClick = !authStorage.directPlayOnClick
            refreshLabels()
        }
        binding.btnSettingQuality.setOnClickListener {
            authStorage.cyclePreferredQuality()
            refreshLabels()
        }
        binding.btnSettingCodec.setOnClickListener {
            authStorage.cyclePreferredCodec()
            refreshLabels()
        }
        binding.btnSettingAudioPolicy.setOnClickListener {
            authStorage.preferDolbyAudio = !authStorage.preferDolbyAudio
            refreshLabels()
        }
        binding.btnSettingAutoPlayNext.setOnClickListener {
            authStorage.cyclePlayEndMode()
            refreshLabels()
        }
        binding.btnSettingUpNextCountdown.setOnClickListener {
            authStorage.upNextCountdownEnabled = !authStorage.upNextCountdownEnabled
            refreshLabels()
        }
        binding.btnSettingOnlineWatching.setOnClickListener {
            authStorage.showOnlineWatchingEnabled = !authStorage.showOnlineWatchingEnabled
            refreshLabels()
        }
        binding.btnSettingChapterMarkers.setOnClickListener {
            authStorage.showChapterMarkersEnabled = !authStorage.showChapterMarkersEnabled
            refreshLabels()
        }
        binding.btnSettingMiniProgress.setOnClickListener {
            authStorage.miniProgressBarEnabled = !authStorage.miniProgressBarEnabled
            refreshLabels()
        }
        binding.btnSettingSubtitle.setOnClickListener {
            authStorage.cycleSubtitleAutoMode()
            refreshLabels()
        }
        binding.btnSettingSubtitleSize.setOnClickListener {
            authStorage.cycleSubtitleTextSizeSp()
            refreshLabels()
        }
        binding.btnSettingSeekStep.setOnClickListener {
            authStorage.cycleSeekStepSec()
            refreshLabels()
        }
        binding.btnSettingRememberSpeed.setOnClickListener {
            authStorage.rememberPlaybackSpeed = !authStorage.rememberPlaybackSpeed
            refreshLabels()
        }
        binding.btnSettingIpPref.setOnClickListener {
            authStorage.cycleIpPreference()
            refreshLabels()
        }

        binding.btnSettingSponsor.setOnClickListener {
            authStorage.sponsorBlockEnabled = !authStorage.sponsorBlockEnabled
            refreshLabels()
        }
        binding.btnSettingDanmaku.setOnClickListener {
            authStorage.danmakuEnabled = !authStorage.danmakuEnabled
            refreshLabels()
        }
        binding.btnSettingDanmakuSize.setOnClickListener {
            authStorage.danmakuTextSizeSp = when (authStorage.danmakuTextSizeSp.toInt()) {
                18 -> 20f
                20 -> 24f
                24 -> 28f
                else -> 18f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuAlpha.setOnClickListener {
            authStorage.danmakuAlpha = when {
                authStorage.danmakuAlpha < 0.65f -> 0.85f
                authStorage.danmakuAlpha < 0.95f -> 1.0f
                else -> 0.55f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuArea.setOnClickListener {
            authStorage.danmakuAreaRatio = when {
                authStorage.danmakuAreaRatio < 0.4f -> 0.5f
                authStorage.danmakuAreaRatio < 0.7f -> 0.75f
                authStorage.danmakuAreaRatio < 0.95f -> 1.0f
                else -> 0.3f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuSpeed.setOnClickListener {
            authStorage.danmakuSpeedFactor = when {
                authStorage.danmakuSpeedFactor < 0.85f -> 1.0f
                authStorage.danmakuSpeedFactor < 1.15f -> 1.3f
                authStorage.danmakuSpeedFactor < 1.45f -> 1.6f
                else -> 0.7f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuDensity.setOnClickListener {
            authStorage.danmakuMaxCount = when (authStorage.danmakuMaxCount) {
                15 -> 30
                30 -> 45
                45 -> 80
                else -> 15
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuStroke.setOnClickListener {
            authStorage.danmakuStrokeWidth = when {
                authStorage.danmakuStrokeWidth < 2.2f -> 3.0f
                authStorage.danmakuStrokeWidth < 3.8f -> 4.5f
                else -> 1.5f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuBold.setOnClickListener {
            authStorage.danmakuBold = !authStorage.danmakuBold
            refreshLabels()
        }
        binding.btnSettingDanmakuSpacing.setOnClickListener {
            authStorage.danmakuLineSpacing = when {
                authStorage.danmakuLineSpacing < 1.24f -> 1.32f
                authStorage.danmakuLineSpacing < 1.44f -> 1.55f
                else -> 1.15f
            }
            refreshLabels()
        }
        binding.btnSettingDanmakuBlockTop.setOnClickListener {
            authStorage.danmakuBlockTop = !authStorage.danmakuBlockTop
            refreshLabels()
        }
        binding.btnSettingDanmakuBlockBottom.setOnClickListener {
            authStorage.danmakuBlockBottom = !authStorage.danmakuBlockBottom
            refreshLabels()
        }
        binding.btnSettingDanmakuBlockScroll.setOnClickListener {
            authStorage.danmakuBlockScroll = !authStorage.danmakuBlockScroll
            refreshLabels()
        }
        binding.btnSettingDanmakuColor.setOnClickListener {
            authStorage.danmakuBlockColorful = !authStorage.danmakuBlockColorful
            refreshLabels()
        }
        binding.btnSettingDanmakuMerge.setOnClickListener {
            authStorage.danmakuMergeRepeat = !authStorage.danmakuMergeRepeat
            refreshLabels()
        }
        binding.btnSettingDanmakuCloud.setOnClickListener {
            authStorage.danmakuCloudBlockEnabled = !authStorage.danmakuCloudBlockEnabled
            refreshLabels()
        }
        binding.btnSettingDanmakuBlock.setOnClickListener {
            TvDarkModal.showTextInput(
                context = this,
                title = "本地弹幕屏蔽词",
                initialText = authStorage.danmakuBlockKeywords,
                hint = "多个词用逗号分隔，例如：剧透,引战",
                confirmLabel = "保存"
            ) { keywords ->
                authStorage.danmakuBlockKeywords = keywords
                refreshLabels()
            }
        }

        binding.btnSettingSidebarAlpha.setOnClickListener {
            authStorage.playerSidebarAlpha = when {
                authStorage.playerSidebarAlpha < 0.7f -> 0.85f
                authStorage.playerSidebarAlpha < 0.92f -> 0.96f
                else -> 0.65f
            }
            refreshLabels()
        }
        binding.btnSettingHoverPreview.setOnClickListener {
            authStorage.hoverPreviewEnabled = !authStorage.hoverPreviewEnabled
            refreshLabels()
        }
        binding.btnSettingAmbientBackdrop.setOnClickListener {
            authStorage.ambientBackdropEnabled = !authStorage.ambientBackdropEnabled
            refreshLabels()
        }
        binding.btnSettingAutoRefreshRecommend.setOnClickListener {
            authStorage.autoRefreshRecommendOnSwitch = !authStorage.autoRefreshRecommendOnSwitch
            refreshLabels()
        }
        binding.btnSettingShowClock.setOnClickListener {
            authStorage.showClockEnabled = !authStorage.showClockEnabled
            refreshLabels()
        }
        binding.btnSettingOverscanMargin.setOnClickListener {
            authStorage.overscanSafeMarginEnabled = !authStorage.overscanSafeMarginEnabled
            refreshLabels()
        }
        binding.btnSettingHomeTheme.setOnClickListener {
            authStorage.cycleHomeThemeMode()
            binding.root.setBackgroundResource(authStorage.homeThemeDrawableRes())
            refreshLabels()
        }
        binding.btnSettingBlurEffect.setOnClickListener {
            authStorage.blurEffectEnabled = !authStorage.blurEffectEnabled
            refreshLabels()
        }
        binding.btnSettingDiscoverPartitions.setOnClickListener { showDiscoverPartitionsManager() }
        binding.btnSettingTitleFilter.setOnClickListener { showTitleFilterManager() }
        binding.btnSettingClearDislike.setOnClickListener {
            authStorage.clearNegativeFeedback()
            BiliApp.recommendEngine.clearSeenSession()
            refreshLabels()
            TvToast.show(this, "已清空不感兴趣与屏蔽 UP 列表")
        }
        binding.btnSettingClearCache.setOnClickListener {
            clearImageCachesAsync()
        }

        binding.btnSettingCookieCheck.setOnClickListener {
            refreshCookieHealth(interactive = true)
        }
        refreshCookieHealth(interactive = false)
        binding.btnSettingUpdateRepo.setOnClickListener {
            TvDarkModal.showTextInput(
                context = this,
                title = "设置自动更新 GitHub 仓库",
                initialText = authStorage.githubRepo,
                hint = "格式：你的用户名/仓库名，例如 zcc0402/BTV",
                confirmLabel = "保存"
            ) { repo ->
                authStorage.githubRepo = repo
                refreshLabels()
            }
        }
        binding.btnSettingCheckUpdate.setOnClickListener { checkForUpdateInteractive() }
        binding.btnSettingLogs.setOnClickListener { openDiagnosticLogs() }
    }

    private fun refreshCookieHealth(interactive: Boolean) {
        if (!authStorage.isLoggedIn()) {
            binding.btnSettingCookieCheck.text = "登录凭证检测  ·  未登录（点击扫码登录）"
            if (interactive) startActivity(Intent(this, LoginActivity::class.java))
            return
        }
        binding.btnSettingCookieCheck.text = "登录凭证检测  ·  检测中…"
        lifecycleScope.launch {
            val st = BiliApp.biliApi.checkCookieStatus()
            val label = when {
                !st.loggedIn -> "已失效（点击重新扫码）"
                st.needsRefresh -> "需要续期（点击重新扫码）"
                else -> "正常 (${st.uname.ifBlank { "已登录" }})"
            }
            binding.btnSettingCookieCheck.text = "登录凭证检测  ·  $label"
            if (interactive) {
                if (!st.loggedIn || st.needsRefresh) {
                    TvToast.show(this@SettingsActivity, st.message)
                    startActivity(Intent(this@SettingsActivity, LoginActivity::class.java))
                } else {
                    TvToast.show(this@SettingsActivity, "Cookie 登录态健康，无需续期")
                }
            }
        }
    }

    private fun setupAccounts() {
        val accounts = authStorage.getSavedAccounts()
        accountAdapter = ChipAdapter { idx, _ ->
            val acc = accounts.getOrNull(idx) ?: return@ChipAdapter
            authStorage.switchAccount(acc)
            accountAdapter.setSelected(idx)
            TvToast.show(this, "已切换账号: ${acc.uname}")
            setResult(RESULT_OK)
        }
        binding.rvAccounts.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvAccounts.adapter = accountAdapter
        val currentIdx = accounts.indexOfFirst { it.uid == authStorage.dedeUserId }
        if (accounts.isEmpty()) {
            accountAdapter.submit(listOf("暂无已保存账号（请先扫码登录）"), -1)
        } else {
            accountAdapter.submit(accounts.map { "${it.uname} (${it.uid.takeLast(4)})" }, currentIdx)
        }
    }

    private fun refreshLabels() {
        binding.btnSettingClickMode.text =
            "点击视频卡片行为  ·  ${if (authStorage.directPlayOnClick) "直接秒播（长按看详情）" else "先进入详情页"}"
        binding.btnSettingQuality.text = "默认画质  ·  ${authStorage.preferredQualityLabel()}"
        binding.btnSettingCodec.text = "优先硬解编码  ·  ${authStorage.preferredCodecLabel()}"
        binding.btnSettingAudioPolicy.text =
            "音轨输出策略  ·  ${if (authStorage.preferDolbyAudio) "杜比 / Hi-Res 优先" else "仅标准立体声 AAC"}"
        binding.btnSettingAutoPlayNext.text = "播完后行为  ·  ${authStorage.playEndModeLabel()}"
        binding.btnSettingUpNextCountdown.text = "播完前 5 秒连播倒计时浮窗  ·  ${if (authStorage.upNextCountdownEnabled) "开启" else "关闭"}"
        binding.btnSettingOnlineWatching.text = "进度条下方显示「多少人在看」  ·  ${if (authStorage.showOnlineWatchingEnabled) "开启" else "关闭"}"
        binding.btnSettingChapterMarkers.text = "进度条视频章节节点标记  ·  ${if (authStorage.showChapterMarkersEnabled) "开启" else "关闭"}"
        binding.btnSettingMiniProgress.text = "播放器底部极细迷你进度条  ·  ${if (authStorage.miniProgressBarEnabled) "开启" else "关闭"}"
        binding.btnSettingSubtitle.text = "CC / AI 字幕自动策略  ·  ${authStorage.subtitleAutoModeLabel()}"
        binding.btnSettingSubtitleSize.text = "CC / AI 字幕字号  ·  ${authStorage.subtitleTextSizeSp.toInt()} sp"
        binding.btnSettingSeekStep.text = "方向键快进/快退步长  ·  ${authStorage.seekStepSec} 秒"
        binding.btnSettingRememberSpeed.text = "记住上次播放倍速  ·  ${if (authStorage.rememberPlaybackSpeed) "开启 (${authStorage.lastPlaybackSpeed}x)" else "关闭（默认 1.0x）"}"
        binding.btnSettingIpPref.text = "网络 IP 偏好  ·  ${authStorage.ipPreferenceLabel()}"

        binding.btnSettingSponsor.text = "空降助手（自动跳过广告）  ·  ${if (authStorage.sponsorBlockEnabled) "开启" else "关闭"}"
        binding.btnSettingDanmaku.text = "分段弹幕显示  ·  ${if (authStorage.danmakuEnabled) "开启" else "关闭"}"
        binding.btnSettingDanmakuSize.text = "弹幕字号  ·  ${authStorage.danmakuTextSizeSp.toInt()} sp"
        binding.btnSettingDanmakuAlpha.text = "弹幕不透明度  ·  ${(authStorage.danmakuAlpha * 100).toInt()}%"
        binding.btnSettingDanmakuArea.text = "弹幕显示区域  ·  前 ${(authStorage.danmakuAreaRatio * 100).toInt()}% 屏幕"
        val speedLabel = when {
            authStorage.danmakuSpeedFactor < 0.85f -> "慢速 (0.7x)"
            authStorage.danmakuSpeedFactor < 1.15f -> "正常 (1.0x)"
            authStorage.danmakuSpeedFactor < 1.45f -> "较快 (1.3x)"
            else -> "极速 (1.6x)"
        }
        binding.btnSettingDanmakuSpeed.text = "弹幕滚动速度  ·  $speedLabel"
        val densityLabel = when (authStorage.danmakuMaxCount) {
            15 -> "稀疏 (最多15条)"
            30 -> "适中 (最多30条)"
            45 -> "标准 (最多45条)"
            else -> "密集 (最多80条)"
        }
        binding.btnSettingDanmakuDensity.text = "同屏弹幕密度  ·  $densityLabel"
        val strokeLabel = when {
            authStorage.danmakuStrokeWidth < 2.2f -> "细描边"
            authStorage.danmakuStrokeWidth < 3.8f -> "标准描边"
            else -> "粗描边（高亮画面推荐）"
        }
        binding.btnSettingDanmakuStroke.text = "弹幕描边粗细  ·  $strokeLabel"
        binding.btnSettingDanmakuBold.text = "弹幕字体加粗  ·  ${if (authStorage.danmakuBold) "开启" else "关闭"}"
        val spacingLabel = when {
            authStorage.danmakuLineSpacing < 1.24f -> "紧凑"
            authStorage.danmakuLineSpacing < 1.44f -> "标准"
            else -> "宽松"
        }
        binding.btnSettingDanmakuSpacing.text = "弹幕行间距  ·  $spacingLabel"
        binding.btnSettingDanmakuBlockTop.text = "屏蔽顶部固定弹幕  ·  ${if (authStorage.danmakuBlockTop) "开启" else "关闭"}"
        binding.btnSettingDanmakuBlockBottom.text = "屏蔽底部固定弹幕  ·  ${if (authStorage.danmakuBlockBottom) "开启" else "关闭"}"
        binding.btnSettingDanmakuBlockScroll.text = "屏蔽滚动弹幕  ·  ${if (authStorage.danmakuBlockScroll) "开启" else "关闭"}"
        binding.btnSettingDanmakuColor.text = "屏蔽彩色弹幕  ·  ${if (authStorage.danmakuBlockColorful) "开启" else "关闭"}"
        binding.btnSettingDanmakuMerge.text = "合并刷屏重复弹幕  ·  ${if (authStorage.danmakuMergeRepeat) "开启" else "关闭"}"
        binding.btnSettingDanmakuCloud.text = "同步 B 站云端弹幕屏蔽  ·  ${if (authStorage.danmakuCloudBlockEnabled) "开启" else "关闭"}"
        val kwCount = authStorage.getBlockedKeywordList().size
        binding.btnSettingDanmakuBlock.text =
            "本地弹幕屏蔽词  ·  ${if (kwCount == 0) "未设置（点击添加）" else "已设置 $kwCount 个词"}"

        binding.btnSettingSidebarAlpha.text = "评论侧栏不透明度  ·  ${(authStorage.playerSidebarAlpha * 100).toInt()}%"
        binding.btnSettingHoverPreview.text = "首页焦点悬停动态预览  ·  ${if (authStorage.hoverPreviewEnabled) "开启 (1.5秒触发)" else "关闭"}"
        binding.btnSettingAmbientBackdrop.text = "首页动态背景流光取色  ·  ${if (authStorage.ambientBackdropEnabled) "开启" else "关闭"}"
        binding.btnSettingAutoRefreshRecommend.text = "切回「推荐」自动刷新  ·  ${if (authStorage.autoRefreshRecommendOnSwitch) "开启" else "关闭（保留上次列表）"}"
        binding.btnSettingShowClock.text = "右上角极简时钟显示  ·  ${if (authStorage.showClockEnabled) "开启" else "关闭"}"
        binding.btnSettingOverscanMargin.text = "电视边缘防裁切安全边距  ·  ${if (authStorage.overscanSafeMarginEnabled) "开启（5% 安全区）" else "标准边距"}"
        binding.btnSettingHomeTheme.text = "主页暗色主题配色  ·  ${authStorage.homeThemeLabel()}"
        binding.btnSettingBlurEffect.text = "弹窗实时毛玻璃模糊（Android 12+）  ·  ${if (authStorage.blurEffectEnabled) "开启" else "关闭"}"
        val enabledCnt = authStorage.getEnabledDiscoverPartitions().size
        binding.btnSettingDiscoverPartitions.text = "「发现」页分区显示与置顶  ·  已启用 $enabledCnt/${PartitionCatalog.items.size} 个"
        val titleKwCnt = authStorage.getBlockedTitleKeywordList().size
        binding.btnSettingTitleFilter.text = "首页推荐标题关键词屏蔽  ·  ${if (titleKwCnt == 0) "未设置" else "已屏蔽 $titleKwCnt 个词"}"
        binding.btnSettingClearDislike.text = "清空「不感兴趣」与屏蔽 UP 列表"

        val repoLabel = authStorage.githubRepo.ifBlank { "未设置（点击填写 owner/repo）" }
        binding.btnSettingUpdateRepo.text = "自动更新 GitHub 仓库  ·  $repoLabel"
        binding.btnSettingCheckUpdate.text = "检查软件更新  ·  当前 v${UpdateManager.getCurrentVersionName(this)}"
        binding.btnSettingLogs.text = "诊断与崩溃日志  ·  手机扫码查看 / 导出"
    }

    private fun checkForUpdateInteractive() {
        val repo = authStorage.githubRepo
        if (repo.isBlank()) {
            TvToast.show(this, "请先填写自动更新 GitHub 仓库（owner/repo）")
            return
        }
        TvToast.show(this, "正在检查更新…")
        lifecycleScope.launch {
            val info = runCatching { UpdateManager.checkLatestRelease(this@SettingsActivity, repo) }.getOrNull()
            if (info == null) {
                TvToast.show(this@SettingsActivity, "当前已是最新版本（或暂无 Release 包）")
                return@launch
            }
            TvDarkModal.showMessage(
                context = this@SettingsActivity,
                title = "发现新版本 v${info.versionName}",
                message = info.notes,
                positiveLabel = "立即下载并安装"
            ) {
                lifecycleScope.launch {
                    TvToast.show(this@SettingsActivity, "开始下载 ${info.assetName}…")
                    val res = UpdateManager.downloadAndInstall(this@SettingsActivity, info) { pct ->
                        TvToast.show(this@SettingsActivity, "下载进度 $pct%")
                    }
                    res.onFailure { err ->
                        CrashLogger.logError("UPDATE", "Install failed", err)
                        TvToast.show(this@SettingsActivity, "更新失败: ${err.message}", 3200L)
                    }
                }
            }
        }
    }

    private fun openDiagnosticLogs() {
        activeLogServer?.stop()
        val server = LanLogServer()
        activeLogServer = server
        val url = server.start()
        val qr = url?.let {
            runCatching {
                val matrix = QRCodeWriter().encode(it, BarcodeFormat.QR_CODE, 240, 240)
                val px = IntArray(240 * 240)
                for (y in 0 until 240) {
                    val off = y * 240
                    for (x in 0 until 240) px[off + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
                Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888).apply {
                    setPixels(px, 0, 240, 0, 0, 240, 240)
                }
            }.getOrNull()
        }
        val subtitle = if (url != null) {
            "手机连同一 Wi-Fi 扫码可直接查看/复制完整日志：\n$url\n（关闭弹窗后自动停止共享）"
        } else {
            "当前未获取到局域网 IP，可直接在下方查看最近日志"
        }
        TvDarkModal.showQrDiagnostic(
            context = this,
            title = "诊断与崩溃日志",
            subtitle = subtitle,
            qrBitmap = qr,
            logText = CrashLogger.readRecent(12000),
            onClear = { CrashLogger.clear() },
            onDismiss = {
                server.stop()
                if (activeLogServer === server) activeLogServer = null
            }
        )
    }

    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun clearImageCachesAsync() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val loader = coil.Coil.imageLoader(this@SettingsActivity)
                runCatching { loader.memoryCache?.clear() }
                runCatching { loader.diskCache?.clear() }
            }
            TvToast.show(this@SettingsActivity, "图片缓存已清理")
            refreshCacheLabelAsync()
        }
    }

    private fun refreshCacheLabelAsync() {
        binding.btnSettingClearCache.text = "清理图片缓存  ·  统计中…"
        lifecycleScope.launch {
            val cacheMb = withContext(Dispatchers.IO) {
                var bytes = 0L
                val root = cacheDir.resolve("coil_image_cache")
                if (root.exists()) {
                    for (f in root.walkTopDown()) {
                        kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.let { job ->
                            if (!job.isActive) return@withContext 0.0
                        }
                        if (f.isFile) bytes += f.length()
                    }
                }
                bytes / (1024.0 * 1024.0)
            }
            binding.btnSettingClearCache.text = "清理图片缓存  ·  当前 %.1f MB / 上限 200 MB".format(cacheMb)
        }
    }

    private fun showDiscoverPartitionsManager() {
        val all = PartitionCatalog.items
        val items = listOf("恢复默认分区顺序与全部显示") + all.map { part ->
            val hidden = authStorage.isPartitionHidden(part.rid)
            "${part.name}  ·  ${if (hidden) "已隐藏（点击显示）" else "显示中（点击管理）"}"
        }
        TvDarkModal.showChoiceList(this, "「发现」页分区管理", items) { which ->
            if (which == 0) {
                authStorage.resetDiscoverPartitions()
                refreshLabels()
                TvToast.show(this, "已恢复默认分区设置")
            } else {
                val part = all[which - 1]
                val hidden = authStorage.isPartitionHidden(part.rid)
                val actions = listOf(
                    if (hidden) "显示「${part.name}」分区" else "隐藏「${part.name}」分区",
                    "将「${part.name}」置顶到最前"
                )
                TvDarkModal.showChoiceList(this, "分区 · ${part.name}", actions) { act ->
                    if (act == 0) {
                        authStorage.togglePartitionHidden(part.rid)
                    } else {
                        authStorage.pinPartitionFirst(part.rid)
                        TvToast.show(this, "已将「${part.name}」置顶")
                    }
                    refreshLabels()
                }
            }
        }
    }

    private fun showTitleFilterManager() {
        val cur = authStorage.getBlockedTitleKeywordList()
        val items = listOf(
            "添加屏蔽关键词…",
            if (cur.isEmpty()) "当前无屏蔽词" else "清空全部屏蔽词（${cur.joinToString("、").take(24)}）"
        )
        TvDarkModal.showChoiceList(this, "首页推荐标题关键词屏蔽", items) { which ->
            if (which == 0) {
                TvDarkModal.showTextInput(
                    context = this,
                    title = "添加标题屏蔽词",
                    initialText = "",
                    hint = "输入词组（多个可用逗号分隔，如 营销号,八卦）",
                    confirmLabel = "保存"
                ) { input ->
                    input.split(",", "，").map { it.trim() }.filter { it.isNotEmpty() }.forEach {
                        authStorage.addBlockedTitleKeyword(it)
                    }
                    refreshLabels()
                    TvToast.show(this, "已更新标题屏蔽词，刷新推荐后生效")
                }
            } else if (cur.isNotEmpty()) {
                authStorage.clearBlockedTitleKeywords()
                refreshLabels()
                TvToast.show(this, "已清空标题屏蔽词")
            }
        }
    }

    override fun onDestroy() {
        activeLogServer?.stop()
        activeLogServer = null
        super.onDestroy()
    }
}
