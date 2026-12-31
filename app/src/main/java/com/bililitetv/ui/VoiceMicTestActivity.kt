package com.bililitetv.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bililitetv.R
import com.bililitetv.util.VoiceMicProbeMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 0 Voice Microphone & Remote Key Diagnostic Tool for Xiaomi HyperOS TV (MT9653).
 * Verifies:
 * 1) RECORD_AUDIO permission + AudioManager input device enumeration
 * 2) 16 kHz mono PCM16 AudioRecord capture + real-time RMS/Peak metering + WAV export
 * 3) Remote Voice key interception vs delivery in dispatchKeyEvent
 * 4) Device ABI (32-bit vs 64-bit process), Android version, and hardware model
 */
class VoiceMicTestActivity : AppCompatActivity() {

    companion object {
        private const val TEST_DURATION_MS = 8_000L
        private const val MAX_KEY_LOGS = 18
    }

    private enum class TestMode(val code: Int, val shortName: String, val fileTag: String) {
        APP_ONLY(1, "姿势① 仅 App 录音", "mode1_app_only"),
        REMOTE_KEY_ONLY(2, "姿势② 仅按遥控器语音键", "mode2_remote_key"),
        BOTH_TOGETHER(3, "姿势③ App 录音 + 按语音键", "mode3_both")
    }

    private data class ModeSummary(
        val verdict: String = "未测试",
        val detail: String = "",
        val wavPath: String = ""
    )

    private val audioSources = listOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
        MediaRecorder.AudioSource.MIC to "MIC"
    )
    private var audioSourceIndex = 0
    private var activeMode: TestMode? = null
    private var activeJob: Job? = null
    private var voiceKeyHitsInSession = 0
    private val keyLogs = ArrayDeque<String>()
    private val summaries = mutableMapOf(
        TestMode.APP_ONLY to ModeSummary(),
        TestMode.REMOTE_KEY_ONLY to ModeSummary(),
        TestMode.BOTH_TOGETHER to ModeSummary()
    )
    private var lastSavedPath = "尚未保存（完成录音后自动写入外部目录）"

    private lateinit var tvPermissionBadge: TextView
    private lateinit var tvAudioSourceVal: TextView
    private lateinit var tvActiveStatus: TextView
    private lateinit var pbMeter: ProgressBar
    private lateinit var tvMeterStats: TextView
    private lateinit var tvSummaryBoard: TextView
    private lateinit var tvSavedPath: TextView
    private lateinit var tvDeviceInfo: TextView
    private lateinit var tvInputDevices: TextView
    private lateinit var tvKeyLog: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionUi()
        refreshInputDevices()
        TvToast.show(this, if (granted) "已获得录音权限，可开始三姿势测试" else "未获得录音权限，无法测试麦克风")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        refreshPermissionUi()
        refreshDeviceInfo()
        refreshInputDevices()
        refreshSummaryBoard()
        refreshKeyLogView()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF08090C"))
            setPadding(dp(26), dp(18), dp(26), dp(18))
        }

        // Header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(TextView(this).apply {
            text = "语音拾音测试 (Phase 0 门禁)"
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        titleBox.addView(TextView(this).apply {
            text = "验证小米 HyperOS TV 能否获取遥控器/电视麦克风 · 16kHz 单声道 WAV · 每次采样 8 秒"
            textSize = 12f
            setTextColor(Color.parseColor("#FF9CA3AF"))
            setPadding(0, dp(3), 0, 0)
        })
        header.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val btnBack = makeCompactButton("返回设置") { finish() }
        header.addView(btnBack)
        root.addView(header)

        // Two-column body
        val columns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // Left column: controls + live meter + 3-mode scoreboard
        val leftScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
        }
        val leftBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2), dp(2), dp(10), dp(8))
        }

        // Permission & Source row
        val permBtn = makeActionRow(
            title = "麦克风权限",
            subtitle = "点击申请 RECORD_AUDIO 运行时权限",
            valueInit = "检测中"
        ) {
            if (hasRecordPermission()) {
                TvToast.show(this, "已拥有 RECORD_AUDIO 权限")
            } else {
                permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        tvPermissionBadge = permBtn.second
        leftBox.addView(permBtn.first, rowLp())

        val sourceRow = makeActionRow(
            title = "AudioRecord 音源",
            subtitle = "若某音源静音，可切换 VOICE_RECOGNITION / MIC 复测",
            valueInit = audioSources[audioSourceIndex].second
        ) {
            if (activeJob?.isActive == true) {
                TvToast.show(this, "请先停止当前测试再切换音源")
                return@makeActionRow
            }
            audioSourceIndex = (audioSourceIndex + 1) % audioSources.size
            tvAudioSourceVal.text = "${audioSources[audioSourceIndex].second} ◂▸"
            TvToast.show(this, "已切换音源：${audioSources[audioSourceIndex].second}")
        }
        tvAudioSourceVal = sourceRow.second
        tvAudioSourceVal.text = "${audioSources[audioSourceIndex].second} ◂▸"
        leftBox.addView(sourceRow.first, rowLp())

        // 3 test posture buttons
        leftBox.addView(makeSectionTitle("三姿势对比测试（依次执行，每次 8 秒）"))

        val mode1Row = makeActionRow(
            title = "① 仅按 App 内录音按钮说话",
            subtitle = "不按遥控器语音键！按确定后直接对电视说“测试一二三四五”（测电视本机麦）",
            valueInit = "开始 8s"
        ) { startOrToggleMode(TestMode.APP_ONLY) }
        leftBox.addView(mode1Row.first, rowLp())

        val mode2Row = makeActionRow(
            title = "② 仅按住遥控器语音键说话",
            subtitle = "不启录音，按确定进入 8s 按键监测后，立刻按住遥控器语音键说话（观察小爱是否拦截）",
            valueInit = "监测 8s"
        ) { startOrToggleMode(TestMode.REMOTE_KEY_ONLY) }
        leftBox.addView(mode2Row.first, rowLp())

        val mode3Row = makeActionRow(
            title = "③ App 录音 + 按住遥控器语音键",
            subtitle = "按确定开始 8s 录音，随即按住遥控器语音键说话（测蓝牙遥控器麦能否被第三方拿到）",
            valueInit = "开始 8s"
        ) { startOrToggleMode(TestMode.BOTH_TOGETHER) }
        leftBox.addView(mode3Row.first, rowLp())

        // Utility row: Stop + Refresh + Save Report
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        utilRow.addView(makeCompactButton("停止当前测试") { stopActiveTest(userCancelled = true) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        })
        utilRow.addView(makeCompactButton("刷新输入设备") {
            refreshInputDevices()
            TvToast.show(this, "已刷新音频输入设备列表")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        })
        utilRow.addView(makeCompactButton("导出文本报告") {
            val file = saveDiagnosticReport()
            if (file != null) {
                lastSavedPath = file.absolutePath
                tvSavedPath.text = "最新文件：$lastSavedPath"
                TvToast.show(this, "已保存报告：${file.name}", 2800L)
            } else {
                TvToast.show(this, "保存报告失败")
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        leftBox.addView(utilRow)

        // Live meter card
        val meterCard = makeInfoCard("实时电平监测")
        tvActiveStatus = TextView(this).apply {
            text = "待机：请先确认录音权限，再依次测试 ① ② ③"
            textSize = 13f
            setTextColor(Color.parseColor("#FF22D3EE"))
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }
        meterCard.addView(tvActiveStatus)

        pbMeter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)).apply {
                bottomMargin = dp(6)
            }
        }
        meterCard.addView(pbMeter)

        tvMeterStats = TextView(this).apply {
            text = "RMS: 0 (-96.0 dBFS)  |  峰值: 0 (-96.0 dBFS)  |  电平: 0%"
            textSize = 12f
            setTextColor(Color.parseColor("#FFE5E7EB"))
        }
        meterCard.addView(tvMeterStats)
        leftBox.addView(meterCard, cardLp())

        // 3-mode scoreboard card
        val boardCard = makeInfoCard("三姿势判定汇总（完成测试后可直接拍屏回传）")
        tvSummaryBoard = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#FFF3F4F6"))
            setLineSpacing(4f, 1.15f)
        }
        boardCard.addView(tvSummaryBoard)
        tvSavedPath = TextView(this).apply {
            text = "最新文件：$lastSavedPath"
            textSize = 11f
            setTextColor(Color.parseColor("#FF9CA3AF"))
            setPadding(0, dp(6), 0, 0)
        }
        boardCard.addView(tvSavedPath)
        leftBox.addView(boardCard, cardLp())

        leftScroll.addView(leftBox)
        columns.addView(leftScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.08f))

        // Right column: Device Info + Input Devices + Key Event Log
        val rightScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
        }
        val rightBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(2), dp(2), dp(8))
        }

        val devCard = makeInfoCard("设备与系统信息（ABI 确认）")
        tvDeviceInfo = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFE5E7EB"))
            setLineSpacing(3f, 1.15f)
        }
        devCard.addView(tvDeviceInfo)
        rightBox.addView(devCard, cardLp())

        val inputCard = makeInfoCard("系统枚举音频输入设备 (GET_DEVICES_INPUTS)")
        tvInputDevices = TextView(this).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#FFD1D5DB"))
            setLineSpacing(3f, 1.15f)
        }
        inputCard.addView(tvInputDevices)
        rightBox.addView(inputCard, cardLp())

        val keyCard = makeInfoCard("遥控器按键事件实时日志（语音键检测）")
        tvKeyLog = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FFD1D5DB"))
            setLineSpacing(3f, 1.12f)
        }
        keyCard.addView(tvKeyLog)
        rightBox.addView(keyCard, cardLp())

        rightScroll.addView(rightBox)
        columns.addView(rightScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.92f))

        root.addView(columns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        permBtn.first.post { permBtn.first.requestFocus() }
    }

    private fun rowLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(7)
        }

    private fun cardLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }

    private fun makeSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.parseColor("#FF93C5FD"))
        setTypeface(null, Typeface.BOLD)
        setPadding(dp(4), dp(4), dp(4), dp(6))
    }

    private fun makeInfoCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FF141821"))
                cornerRadius = dp(10).toFloat()
                setStroke(1, Color.parseColor("#28FFFFFF"))
            }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 12.5f
            setTextColor(Color.parseColor("#FF60A5FA"))
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        return card
    }

    private fun makeCompactButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        setBackgroundResource(R.drawable.setting_row_bg)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextColor(Color.parseColor("#FFF2F2F7"))
        isFocusable = true
        isClickable = true
        setOnFocusChangeListener { v, hasFocus ->
            (v as TextView).setTextColor(if (hasFocus) Color.BLACK else Color.parseColor("#FFF2F2F7"))
            v.animate().cancel()
            v.animate().scaleX(if (hasFocus) 1.03f else 1f).scaleY(if (hasFocus) 1.03f else 1f).setDuration(90L).start()
        }
        setOnClickListener { onClick() }
    }

    private fun makeActionRow(
        title: String,
        subtitle: String,
        valueInit: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.setting_row_bg)
            setPadding(dp(14), dp(9), dp(14), dp(9))
            isFocusable = true
            isClickable = true
        }
        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(this).apply {
            text = title
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFF2F2F7"))
        }
        val subTv = TextView(this).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(Color.parseColor("#FF9CA3AF"))
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)

        val valTv = TextView(this).apply {
            text = valueInit
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FF22D3EE"))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2422D3EE"))
                cornerRadius = dp(8).toFloat()
            }
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        row.addView(valTv)
        row.setOnFocusChangeListener { v, hasFocus ->
            titleTv.setTextColor(if (hasFocus) Color.BLACK else Color.parseColor("#FFF2F2F7"))
            subTv.setTextColor(if (hasFocus) Color.parseColor("#FF374151") else Color.parseColor("#FF9CA3AF"))
            valTv.setTextColor(if (hasFocus) Color.parseColor("#FF006B7D") else Color.parseColor("#FF22D3EE"))
            v.animate().cancel()
            v.animate().scaleX(if (hasFocus) 1.02f else 1f).scaleY(if (hasFocus) 1.02f else 1f).setDuration(90L).start()
        }
        row.setOnClickListener { onClick() }
        return row to valTv
    }

    private fun refreshPermissionUi() {
        val granted = hasRecordPermission()
        tvPermissionBadge.text = if (granted) "已授予 ✓" else "点击申请"
    }

    private fun refreshDeviceInfo() {
        val procArch = if (Process.is64Bit()) "64-bit 进程" else "32-bit 进程 (注意: 可能运行 32 位用户态)"
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val abis64 = Build.SUPPORTED_64_BIT_ABIS.joinToString(", ").ifBlank { "无" }
        val abis32 = Build.SUPPORTED_32_BIT_ABIS.joinToString(", ").ifBlank { "无" }
        tvDeviceInfo.text = buildString {
            appendLine("型号：${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.HARDWARE})")
            appendLine("系统：Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.DISPLAY}")
            appendLine("当前进程：$procArch")
            appendLine("SUPPORTED_ABIS：$abis")
            append("64位：[$abis64]  |  32位：[$abis32]")
        }
    }

    private fun refreshInputDevices() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val devices = am?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty()
        if (devices.isEmpty()) {
            tvInputDevices.text = "未枚举到任何音频输入设备（可检查权限或外接麦克风）"
            return
        }
        val lines = devices.mapIndexed { idx, d ->
            val rates = d.sampleRates.take(4).joinToString("/").ifBlank { "任意" }
            val chs = d.channelCounts.joinToString("/").ifBlank { "任意" }
            "${idx + 1}. [ID=${d.id}] ${audioDeviceTypeName(d.type)} · ${d.productName} (率:$rates 声道:$chs)"
        }
        tvInputDevices.text = lines.joinToString("\n")
    }

    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC(内置麦)"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO(蓝牙麦)"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE(USB麦)"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
        AudioDeviceInfo.TYPE_TV_TUNER -> "TV_TUNER"
        else -> "TYPE_$type"
    }

    private fun refreshSummaryBoard() {
        val lines = TestMode.entries.map { mode ->
            val s = summaries[mode] ?: ModeSummary()
            val extra = if (s.detail.isNotBlank()) " — ${s.detail}" else ""
            "${mode.shortName}：${s.verdict}$extra"
        }
        tvSummaryBoard.text = lines.joinToString("\n")
    }

    private fun refreshKeyLogView() {
        if (keyLogs.isEmpty()) {
            tvKeyLog.text = "暂无按键日志。按住遥控器语音键或任意键观察是否传递到本 App…"
            return
        }
        tvKeyLog.text = keyLogs.joinToString("\n")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val actionStr = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> "ACT_${event.action}"
        }
        if (event.repeatCount == 0 || VoiceMicProbeMath.isVoiceRelatedKeyCode(event.keyCode)) {
            val isVoiceKey = VoiceMicProbeMath.isVoiceRelatedKeyCode(event.keyCode) ||
                event.keyCode == KeyEvent.KEYCODE_UNKNOWN
            if (isVoiceKey && event.action == KeyEvent.ACTION_DOWN && activeMode != null) {
                voiceKeyHitsInSession += 1
            }
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val devName = event.device?.name?.take(16).orEmpty().ifBlank { "dev#${event.deviceId}" }
            val tag = if (isVoiceKey) " [★语音/未知键]" else ""
            val line = "$ts $actionStr ${KeyEvent.keyCodeToString(event.keyCode)}(${event.keyCode}) sc=${event.scanCode} [$devName]$tag"
            keyLogs.addFirst(line)
            while (keyLogs.size > MAX_KEY_LOGS) keyLogs.removeLast()
            refreshKeyLogView()
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startOrToggleMode(mode: TestMode) {
        if (activeMode == mode && activeJob?.isActive == true) {
            stopActiveTest(userCancelled = true)
            return
        }
        stopActiveTest(userCancelled = false)

        if (mode == TestMode.REMOTE_KEY_ONLY) {
            startKeyOnlyProbe()
            return
        }

        if (!hasRecordPermission()) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            TvToast.show(this, "请先允许录音权限后再启动测试")
            return
        }
        startAudioCapture(mode)
    }

    private fun stopActiveTest(userCancelled: Boolean) {
        val wasActive = activeJob?.isActive == true
        activeJob?.cancel()
        activeJob = null
        activeMode = null
        pbMeter.progress = 0
        if (wasActive && userCancelled) {
            tvActiveStatus.text = "已手动停止当前测试"
        }
    }

    private fun startKeyOnlyProbe() {
        activeMode = TestMode.REMOTE_KEY_ONLY
        voiceKeyHitsInSession = 0
        tvActiveStatus.text = "姿势② 进行中：请立刻按住遥控器语音键说话（8s 按键监测）…"
        pbMeter.progress = 0
        activeJob = lifecycleScope.launch {
            try {
                val startMs = System.currentTimeMillis()
                while (isActive) {
                    val elapsed = System.currentTimeMillis() - startMs
                    val rem = ((TEST_DURATION_MS - elapsed).coerceAtLeast(0L) / 1000.0)
                    tvMeterStats.text = String.format(
                        Locale.US,
                        "按键监测中 | 已捕获语音相关键：%d 次 | 剩余 %.1fs（若弹出小爱说明被系统拦截）",
                        voiceKeyHitsInSession,
                        rem
                    )
                    if (elapsed >= TEST_DURATION_MS) break
                    delay(150L)
                }
                val verdict = if (voiceKeyHitsInSession > 0) {
                    "✅ App 收到语音键 ($voiceKeyHitsInSession 次)"
                } else {
                    "❌ App 未收到语音键（可能被系统/小爱拦截）"
                }
                summaries[TestMode.REMOTE_KEY_ONLY] = ModeSummary(
                    verdict = verdict,
                    detail = "请结合小爱是否弹出综合判断"
                )
                refreshSummaryBoard()
                tvActiveStatus.text = "姿势② 完成：$verdict"
                saveDiagnosticReport()
            } finally {
                if (activeMode == TestMode.REMOTE_KEY_ONLY) activeMode = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(mode: TestMode) {
        activeMode = mode
        voiceKeyHitsInSession = 0
        val (sourceId, sourceName) = audioSources[audioSourceIndex]
        val guide = if (mode == TestMode.BOTH_TOGETHER) {
            "请立刻按住遥控器语音键说话！"
        } else {
            "请直接对电视说话（不要按遥控器语音键）"
        }
        tvActiveStatus.text = "${mode.shortName} 录音中 [$sourceName]：$guide"

        activeJob = lifecycleScope.launch {
            var recorder: AudioRecord? = null
            val pcmOut = ByteArrayOutputStream(VoiceMicProbeMath.SAMPLE_RATE_HZ * 2 * 9)
            var maxPeak = 0
            var maxRms = 0.0
            var totalSamples = 0L
            var initError: String? = null
            val startMs = System.currentTimeMillis()

            try {
                withContext(Dispatchers.IO) {
                    val minBuf = AudioRecord.getMinBufferSize(
                        VoiceMicProbeMath.SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    if (minBuf <= 0) {
                        initError = "getMinBufferSize 失败 ($minBuf)"
                        return@withContext
                    }
                    val bufBytes = (minBuf * 2).coerceAtLeast(4096)
                    val ar = AudioRecord(
                        sourceId,
                        VoiceMicProbeMath.SAMPLE_RATE_HZ,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes
                    )
                    if (ar.state != AudioRecord.STATE_INITIALIZED) {
                        runCatching { ar.release() }
                        initError = "AudioRecord 初始化失败 (source=$sourceName)"
                        return@withContext
                    }
                    recorder = ar
                    ar.startRecording()
                    val shortBuf = ShortArray(1600) // 100ms chunk @ 16kHz
                    val byteBuf = ByteArray(shortBuf.size * 2)
                    while (isActive && System.currentTimeMillis() - startMs < TEST_DURATION_MS) {
                        val read = ar.read(shortBuf, 0, shortBuf.size)
                        if (read > 0) {
                            totalSamples += read
                            val level = VoiceMicProbeMath.analyzePcm16(shortBuf, read)
                            if (level.peak > maxPeak) maxPeak = level.peak
                            if (level.rms > maxRms) maxRms = level.rms
                            // Pack little-endian PCM16 bytes for WAV
                            var bi = 0
                            for (i in 0 until read) {
                                val v = shortBuf[i].toInt()
                                byteBuf[bi++] = (v and 0xFF).toByte()
                                byteBuf[bi++] = ((v ushr 8) and 0xFF).toByte()
                            }
                            pcmOut.write(byteBuf, 0, read * 2)
                            val remSec = ((TEST_DURATION_MS - (System.currentTimeMillis() - startMs)).coerceAtLeast(0L) / 1000.0)
                            withContext(Dispatchers.Main) {
                                if (!isFinishing && !isDestroyed) {
                                    pbMeter.progress = level.meterPercent
                                    tvMeterStats.text = String.format(
                                        Locale.US,
                                        "RMS: %.0f (%.1f dBFS) | 峰值: %d (%.1f dBFS) | 历史峰值: %d | 剩余 %.1fs",
                                        level.rms, level.rmsDbfs, level.peak, level.peakDbfs, maxPeak, remSec
                                    )
                                }
                            }
                        } else if (read < 0) {
                            initError = "AudioRecord.read 返回错误码 $read"
                            break
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                initError = "录音异常：${t.message ?: t.javaClass.simpleName}"
            } finally {
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                if (activeMode == mode) activeMode = null
            }

            if (isFinishing || isDestroyed) return@launch
            pbMeter.progress = 0
            if (initError != null && totalSamples == 0L) {
                summaries[mode] = ModeSummary(verdict = "❌ 录音失败", detail = initError.orEmpty())
                tvActiveStatus.text = "${mode.shortName} 失败：$initError"
                refreshSummaryBoard()
                return@launch
            }

            val pcmBytes = pcmOut.toByteArray()
            val wavFile = withContext(Dispatchers.IO) { saveWavFile(mode.fileTag, pcmBytes) }
            val verdict = VoiceMicProbeMath.judgeVoiceActivity(maxPeak, maxRms)
            val keyHint = if (mode == TestMode.BOTH_TOGETHER) " · 语音键${voiceKeyHitsInSession}次" else ""
            val detail = String.format(
                Locale.US,
                "峰值=%d, 最大RMS=%.0f, 音源=%s%s",
                maxPeak, maxRms, sourceName, keyHint
            )
            summaries[mode] = ModeSummary(
                verdict = verdict.badge,
                detail = detail,
                wavPath = wavFile?.absolutePath.orEmpty()
            )
            if (wavFile != null) {
                lastSavedPath = wavFile.absolutePath
                tvSavedPath.text = "最新文件：$lastSavedPath"
            }
            tvActiveStatus.text = "${mode.shortName} 完成：${verdict.badge} ($detail)"
            refreshSummaryBoard()
            saveDiagnosticReport()
        }
    }

    private fun probeOutputDir(): File {
        val base = getExternalFilesDir("voice_phase0") ?: File(filesDir, "voice_phase0")
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun saveWavFile(tag: String, pcmBytes: ByteArray): File? = runCatching {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(probeOutputDir(), "phase0_${tag}_$ts.wav")
        FileOutputStream(out).use { fos ->
            fos.write(VoiceMicProbeMath.buildWavHeader(pcmBytes.size))
            fos.write(pcmBytes)
        }
        out
    }.getOrNull()

    private fun saveDiagnosticReport(): File? = runCatching {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(probeOutputDir(), "phase0_report_$ts.txt")
        val report = buildString {
            appendLine("=== BTV Phase 0 Voice Mic Probe Report ===")
            appendLine("Time: $ts")
            appendLine()
            appendLine("[Device]")
            appendLine(tvDeviceInfo.text)
            appendLine()
            appendLine("[Permission]")
            appendLine("RECORD_AUDIO=${hasRecordPermission()}, AudioSource=${audioSources[audioSourceIndex].second}")
            appendLine()
            appendLine("[Input Devices]")
            appendLine(tvInputDevices.text)
            appendLine()
            appendLine("[Mode Results]")
            TestMode.entries.forEach { m ->
                val s = summaries[m] ?: ModeSummary()
                appendLine("${m.shortName}: ${s.verdict} | ${s.detail} | wav=${s.wavPath}")
            }
            appendLine()
            appendLine("[Recent Key Events]")
            keyLogs.forEach { appendLine(it) }
        }
        out.writeText(report, Charsets.UTF_8)
        out
    }.getOrNull()

    override fun onStop() {
        super.onStop()
        // Never hold microphone in background
        stopActiveTest(userCancelled = false)
    }

    override fun onDestroy() {
        stopActiveTest(userCancelled = false)
        super.onDestroy()
    }
}
