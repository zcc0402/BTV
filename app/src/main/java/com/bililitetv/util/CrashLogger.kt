package com.bililitetv.util

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Local rotating crash & diagnostic logger using a dedicated background writer thread
 * so normal UI logging never performs synchronous disk I/O on the Main thread.
 */
object CrashLogger {

    private const val MAX_LOG_BYTES = 512 * 1024L
    private lateinit var logFile: File
    private val fileLock = Any()
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val writerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BtvCrashLogger").apply { isDaemon = true }
    }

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
            // Write crash synchronously on the crashing thread without waiting on queued tasks.
            writeLineInternal("E", "CRASH", formatError("Uncaught on thread=${thread.name}", throwable))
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

    fun logInfo(tag: String, msg: String) {
        if (!installed) return
        writerExecutor.execute { writeLineInternal("I", tag, msg) }
    }

    fun logError(tag: String, msg: String, err: Throwable? = null) {
        if (!installed) return
        val detail = formatError(msg, err)
        writerExecutor.execute { writeLineInternal("E", tag, detail) }
    }

    private fun formatError(msg: String, err: Throwable?): String {
        return if (err != null) {
            val sw = StringWriter()
            err.printStackTrace(PrintWriter(sw))
            "$msg\n${sw.toString().take(3000)}"
        } else {
            msg
        }
    }

    private fun writeLineInternal(level: String, tag: String, body: String) {
        if (!installed) return
        synchronized(fileLock) {
            runCatching {
                if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
                    val tail = logFile.readText(Charsets.UTF_8).takeLast((MAX_LOG_BYTES / 2).toInt())
                    logFile.writeText("--- LOG ROTATED ---\n$tail", Charsets.UTF_8)
                }
                val ts = dateFmt.format(Date())
                logFile.appendText("[$ts][$level][$tag] $body\n", Charsets.UTF_8)
            }
        }
    }

    fun readRecent(maxChars: Int = 16000): String {
        if (!installed) return "暂无诊断日志"
        synchronized(fileLock) {
            if (!logFile.exists()) return "暂无诊断日志"
            val txt = runCatching { logFile.readText(Charsets.UTF_8) }.getOrDefault("")
            return if (txt.isBlank()) "暂无诊断日志" else txt.takeLast(maxChars)
        }
    }

    fun clear() {
        if (!installed) return
        writerExecutor.execute {
            synchronized(fileLock) {
                runCatching { logFile.writeText("", Charsets.UTF_8) }
            }
        }
    }
}
