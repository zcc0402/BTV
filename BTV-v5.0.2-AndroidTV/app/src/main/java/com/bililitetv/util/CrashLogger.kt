package com.bililitetv.util

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local rotating crash & diagnostic logger so bugs never rely on manual adb or memory.
 */
object CrashLogger {

    private const val MAX_LOG_BYTES = 512 * 1024L
    private lateinit var logFile: File
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        val dir = File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        logFile = File(dir, "bililitetv.log")
        installed = true

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            logError("CRASH", "Uncaught on thread=${thread.name}", throwable)
            prevHandler?.uncaughtException(thread, throwable)
        }

        val ver = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrDefault("?")
        logInfo(
            "BOOT",
            "BTV v$ver | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | HEVC=${CodecHelper.supportsHevc()} AV1=${CodecHelper.supportsAv1()} DV=${CodecHelper.supportsDolbyVision()}"
        )
    }

    @Synchronized
    fun logInfo(tag: String, msg: String) {
        appendLine("I", tag, msg)
    }

    @Synchronized
    fun logError(tag: String, msg: String, err: Throwable? = null) {
        val detail = if (err != null) {
            val sw = StringWriter()
            err.printStackTrace(PrintWriter(sw))
            "$msg\n${sw.toString().take(3000)}"
        } else {
            msg
        }
        appendLine("E", tag, detail)
    }

    private fun appendLine(level: String, tag: String, body: String) {
        if (!installed) return
        runCatching {
            if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
                val tail = logFile.readText(Charsets.UTF_8).takeLast((MAX_LOG_BYTES / 2).toInt())
                logFile.writeText("--- LOG ROTATED ---\n$tail", Charsets.UTF_8)
            }
            val ts = dateFmt.format(Date())
            logFile.appendText("[$ts][$level][$tag] $body\n", Charsets.UTF_8)
        }
    }

    @Synchronized
    fun readRecent(maxChars: Int = 16000): String {
        if (!installed || !logFile.exists()) return "暂无诊断日志"
        val txt = runCatching { logFile.readText(Charsets.UTF_8) }.getOrDefault("")
        return if (txt.isBlank()) "暂无诊断日志" else txt.takeLast(maxChars)
    }

    @Synchronized
    fun clear() {
        if (!installed) return
        runCatching { logFile.writeText("", Charsets.UTF_8) }
    }
}
