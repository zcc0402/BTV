package com.bililitetv.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.recyclerview.widget.LinearLayoutManager
import com.bililitetv.BiliApp
import com.bililitetv.data.AuthStorage
import com.bililitetv.databinding.ActivitySettingsBinding
import com.bililitetv.util.CrashLogger
import com.bililitetv.util.LanLogServer
import com.bililitetv.util.UpdateManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var authStorage: AuthStorage
    private lateinit var accountAdapter: ChipAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        authStorage = BiliApp.authStorage

        fun selectCategory(idx: Int) {
            binding.catInteraction.isSelected = (idx == 0)
            binding.catDanmaku.isSelected = (idx == 1)
            binding.catStorage.isSelected = (idx == 2)
        }
        selectCategory(0)
        binding.catInteraction.setOnClickListener { selectCategory(0); binding.btnSettingClickMode.requestFocus() }
        binding.catDanmaku.setOnClickListener { selectCategory(1); binding.btnSettingSponsor.requestFocus() }
        binding.catStorage.setOnClickListener { selectCategory(2); binding.btnSettingClearCache.requestFocus() }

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
        binding.btnSettingSubtitle.setOnClickListener {
            authStorage.subtitleEnabled = !authStorage.subtitleEnabled
            refreshLabels()
        }
        binding.btnSettingIpPref.setOnClickListener {
            authStorage.cycleIpPreference()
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
        binding.btnSettingSidebarAlpha.setOnClickListener {
            authStorage.playerSidebarAlpha = when {
                authStorage.playerSidebarAlpha < 0.7f -> 0.85f
                authStorage.playerSidebarAlpha < 0.92f -> 0.96f
                else -> 0.65f
            }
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
        binding.btnSettingUpdateRepo.setOnClickListener {
            TvDarkModal.showTextInput(
                context = this,
                title = "设置自动更新 GitHub 仓库",
                initialText = authStorage.githubRepo,
                hint = "格式：你的用户名/仓库名，例如 zhangsan/BTV",
                confirmLabel = "保存"
            ) { repo ->
                authStorage.githubRepo = repo
                refreshLabels()
            }
        }
        binding.btnSettingCheckUpdate.setOnClickListener {
            checkForUpdateInteractive()
        }
        binding.btnSettingLogs.setOnClickListener {
            openDiagnosticLogs()
        }
        binding.btnSettingClearDislike.setOnClickListener {
            authStorage.clearNegativeFeedback()
            BiliApp.recommendEngine.clearSeenSession()
            refreshLabels()
            Toast.makeText(this, "已清空不感兴趣与屏蔽 UP 列表", Toast.LENGTH_SHORT).show()
        }
        binding.btnSettingClearCache.setOnClickListener {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    cacheDir.resolve("coil_image_cache").deleteRecursively()
                }
                Toast.makeText(this@SettingsActivity, "图片缓存已清理", Toast.LENGTH_SHORT).show()
                refreshCacheLabelAsync()
            }
        }

        val accounts = authStorage.getSavedAccounts()
        accountAdapter = ChipAdapter { idx, _ ->
            val acc = accounts.getOrNull(idx) ?: return@ChipAdapter
            authStorage.switchAccount(acc)
            accountAdapter.setSelected(idx)
            Toast.makeText(this, "已切换账号: ${acc.uname}", Toast.LENGTH_SHORT).show()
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

        refreshLabels()
        refreshCacheLabelAsync()
        binding.btnSettingClickMode.requestFocus()
    }

    private fun refreshLabels() {
        binding.btnSettingClickMode.text =
            "点击视频卡片行为：${if (authStorage.directPlayOnClick) "直接秒播（长按看详情）" else "先进入详情页"}"
        binding.btnSettingQuality.text = "默认画质：${authStorage.preferredQualityLabel()}"
        binding.btnSettingCodec.text = "优先硬解编码：${authStorage.preferredCodecLabel()}"
        binding.btnSettingAudioPolicy.text =
            "音轨输出策略：${if (authStorage.preferDolbyAudio) "杜比音效 / Hi-Res 优先（异常自动降级 AAC）" else "仅标准立体声 AAC（外接蓝牙/老功放推荐）"}"
        binding.btnSettingAutoPlayNext.text =
            "单 P 播完自动连播相关推荐：${if (authStorage.autoPlayRelated) "开" else "关"}"
        binding.btnSettingSponsor.text =
            "空降助手 (自动跳过广告)：${if (authStorage.sponsorBlockEnabled) "开" else "关"}"
        binding.btnSettingDanmaku.text =
            "分段弹幕显示：${if (authStorage.danmakuEnabled) "开" else "关"}"
        binding.btnSettingDanmakuSize.text =
            "弹幕字号：${authStorage.danmakuTextSizeSp.toInt()} sp"
        binding.btnSettingDanmakuAlpha.text =
            "弹幕透明度：${(authStorage.danmakuAlpha * 100).toInt()}%"
        binding.btnSettingDanmakuArea.text =
            "弹幕显示区域：前 ${(authStorage.danmakuAreaRatio * 100).toInt()}% 屏幕"
        val kwCount = authStorage.getBlockedKeywordList().size
        binding.btnSettingDanmakuBlock.text =
            "弹幕屏蔽词：${if (kwCount == 0) "未设置（点击添加）" else "已设置 $kwCount 个词"}"
        binding.btnSettingSidebarAlpha.text =
            "播放评论侧栏不透明度：${(authStorage.playerSidebarAlpha * 100).toInt()}%"
        val repoLabel = authStorage.githubRepo.ifBlank { "未设置（点击填写 owner/repo）" }
        binding.btnSettingUpdateRepo.text = "自动更新仓库：$repoLabel"
        binding.btnSettingCheckUpdate.text = "检查软件更新（当前 v${UpdateManager.getCurrentVersionName(this)}）"
        binding.btnSettingLogs.text = "诊断与崩溃日志（扫码手机查看 / 导出）"
    }

    private fun checkForUpdateInteractive() {
        val repo = authStorage.githubRepo
        if (repo.isBlank()) {
            Toast.makeText(this, "请先填写自动更新 GitHub 仓库（owner/repo）", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val info = runCatching { UpdateManager.checkLatestRelease(this@SettingsActivity, repo) }.getOrNull()
            if (info == null) {
                Toast.makeText(this@SettingsActivity, "当前已是最新版本（或暂无 Release 包）", Toast.LENGTH_SHORT).show()
                return@launch
            }
            TvDarkModal.showMessage(
                context = this@SettingsActivity,
                title = "发现新版本 v${info.versionName}",
                message = info.notes,
                positiveLabel = "立即下载并安装"
            ) {
                lifecycleScope.launch {
                    Toast.makeText(this@SettingsActivity, "开始下载 ${info.assetName}…", Toast.LENGTH_SHORT).show()
                    val res = UpdateManager.downloadAndInstall(this@SettingsActivity, info) { pct ->
                        Toast.makeText(this@SettingsActivity, "下载进度 $pct%", Toast.LENGTH_SHORT).show()
                    }
                    res.onFailure { err ->
                        CrashLogger.logError("UPDATE", "Install failed", err)
                        Toast.makeText(this@SettingsActivity, "更新失败: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun openDiagnosticLogs() {
        val server = LanLogServer()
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
            onDismiss = { server.stop() }
        )
    }

    private fun refreshCacheLabelAsync() {
        binding.btnSettingClearCache.text = "清理图片缓存（统计中… / 上限 200 MB）"
        lifecycleScope.launch {
            val cacheMb = withContext(Dispatchers.IO) {
                val bytes = cacheDir.resolve("coil_image_cache").walkTopDown().filter { it.isFile }.sumOf { it.length() }
                bytes / (1024.0 * 1024.0)
            }
            binding.btnSettingClearCache.text = "清理图片缓存（当前 %.1f MB / 上限 200 MB）".format(cacheMb)
        }
    }
}
