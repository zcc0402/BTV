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
    private val entryHeaderRegex = Regex("""^\[(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\.\d{3}]\[([IE])]\[([A-Z0-9_]+)] (.*)$""")
    private val cdnIndexRegex = Regex("""cdn=\d+""")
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
        writerExecutor.execute {
            val hevc = CodecHelper.supportsHevc()
            val av1 = CodecHelper.supportsAv1()
            val dv = CodecHelper.supportsDolbyVision()
            writeLineInternal(
                "I",
                "BOOT",
                "BTV v$ver | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | HEVC=$hevc AV1=$av1 DV=$dv"
            )
        }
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

    fun getLogSizeBytes(): Long {
        if (!installed) return 0L
        synchronized(fileLock) {
            return if (logFile.exists()) logFile.length() else 0L
        }
    }

    private data class ParsedEntry(
        val ts: String,
        val level: String,
        val tag: String,
        val headline: String,
        val detailLines: MutableList<String> = mutableListOf()
    )

    private data class DigestGroup(
        val level: String,
        val tag: String,
        val sampleHeadline: String,
        val compactCause: List<String>,
        var count: Int,
        val firstTs: String,
        var lastTs: String
    )

    /**
     * Produces a compact, deduplicated diagnostic digest suitable for 1-tap copy & sharing.
     * Collapses repeated identical stack traces into occurrence counts and trims Android framework boilerplate.
     */
    fun buildDigest(maxChars: Int = 8000): String {
        val raw = readRecent(250_000)
        if (raw == "暂无诊断日志" || raw.isBlank()) return "暂无诊断日志"

        val entries = mutableListOf<ParsedEntry>()
        for (line in raw.lineSequence()) {
            val match = entryHeaderRegex.matchEntire(line)
            if (match != null) {
                entries.add(
                    ParsedEntry(
                        ts = match.groupValues[1],
                        level = match.groupValues[2],
                        tag = match.groupValues[3],
                        headline = match.groupValues[4].trim()
                    )
                )
            } else if (entries.isNotEmpty() && line.isNotBlank() && !line.startsWith("--- LOG ROTATED")) {
                entries.last().detailLines.add(line)
            }
        }

        if (entries.isEmpty()) return raw.takeLast(maxChars)

        val bootEntries = entries.filter { it.tag == "BOOT" }
        val nonBootEntries = entries.filter { it.tag != "BOOT" }

        val grouped = LinkedHashMap<String, DigestGroup>()
        for (e in nonBootEntries) {
            val causes = extractCompactCause(e.detailLines)
            val normHead = cdnIndexRegex.replace(e.headline, "cdn=*")
            val causeKey = causes.joinToString("|")
            val sig = "${e.level}|${e.tag}|$normHead|$causeKey"
            val existing = grouped[sig]
            if (existing != null) {
                existing.count += 1
                existing.lastTs = e.ts
            } else {
                grouped[sig] = DigestGroup(
                    level = e.level,
                    tag = e.tag,
                    sampleHeadline = e.headline,
                    compactCause = causes,
                    count = 1,
                    firstTs = e.ts,
                    lastTs = e.ts
                )
            }
        }

        val sizeKb = String.format(Locale.US, "%.1f", raw.toByteArray(Charsets.UTF_8).size / 1024.0)
        val out = buildString {
            appendLine("=== BTV 精简诊断摘要 ===")
            appendLine("原始日志: ${sizeKb} KB | 共 ${entries.size} 条记录 -> 去重后 ${grouped.size} 类事件")
            if (bootEntries.isNotEmpty()) {
                appendLine()
                appendLine("[最近启动]")
                for (b in bootEntries.takeLast(3)) {
                    appendLine("[${b.ts}] ${b.headline}")
                }
            }
            if (grouped.isNotEmpty()) {
                appendLine()
                appendLine("[异常与关键事件（已自动折叠重复堆栈）]")
                val recentGroups = grouped.values.toList().takeLast(30)
                for (g in recentGroups) {
                    val timeSpan = if (g.count == 1) {
                        g.lastTs
                    } else {
                        "${g.firstTs.substringAfter(' ')} ~ ${g.lastTs.substringAfter(' ')} ×${g.count}"
                    }
                    appendLine("[$timeSpan][${g.level}][${g.tag}] ${g.sampleHeadline}")
                    for (c in g.compactCause) {
                        appendLine("  $c")
                    }
                }
            } else {
                appendLine()
                appendLine("暂无异常或错误记录。")
            }
        }.trim()

        return if (out.length > maxChars) out.takeLast(maxChars) else out
    }

    private fun extractCompactCause(detailLines: List<String>): List<String> {
        if (detailLines.isEmpty()) return emptyList()
        val picked = mutableListOf<String>()
        val firstLine = detailLines.first().trim()
        if (firstLine.isNotEmpty()) {
            picked.add(firstLine.take(220))
        }
        for (line in detailLines.drop(1)) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Caused by:")) {
                picked.add(trimmed.take(220))
            }
            if (picked.size >= 4) break
        }
        if (picked.size == 1) {
            val appFrame = detailLines.drop(1)
                .map { it.trim() }
                .firstOrNull { it.startsWith("at com.bililitetv.") }
            if (appFrame != null) {
                picked.add(appFrame.take(180))
            }
        }
        return picked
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
