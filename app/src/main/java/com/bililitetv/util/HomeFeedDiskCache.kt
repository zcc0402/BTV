package com.bililitetv.util

import com.bililitetv.BiliApp
import com.bililitetv.model.VideoItem
import kotlinx.coroutines.launch
import java.io.File

/**
 * Lightweight, zero-reflection disk snapshot for the homepage recommend feed.
 * Persists up to [MAX_ITEMS] VideoItems in a compact escaped TSV file under cacheDir,
 * isolated by account key so returning cold starts render cards immediately (<50ms)
 * instead of waiting for a network round-trip.
 */
object HomeFeedDiskCache {
    private const val FILE_NAME = "home_recommend_snapshot.tsv"
    private const val FORMAT_VERSION = "v1"
    const val MAX_ITEMS = 16
    const val TTL_MS = 24L * 60 * 60 * 1000
    const val STALE_REFRESH_MS = 5L * 60 * 1000

    data class Snapshot(
        val items: List<VideoItem>,
        val savedAtMs: Long
    )

    private val fileLock = Any()

    fun saveAsync(cacheDir: File, accountKey: String, items: List<VideoItem>) {
        if (items.isEmpty()) return
        val copy = items.take(MAX_ITEMS).toList()
        BiliApp.appScope.launch {
            runCatching { save(cacheDir, accountKey, copy) }
        }
    }

    fun save(
        cacheDir: File,
        accountKey: String,
        items: List<VideoItem>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (items.isEmpty()) return
        val payload = encode(accountKey, items.take(MAX_ITEMS), nowMs)
        synchronized(fileLock) {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val target = File(cacheDir, FILE_NAME)
            val tmp = File(cacheDir, "$FILE_NAME.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun load(
        cacheDir: File,
        accountKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Snapshot? {
        val raw = synchronized(fileLock) {
            val file = File(cacheDir, FILE_NAME)
            if (!file.isFile || file.length() <= 0L) return null
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        }
        return decode(raw, expectedAccountKey = accountKey, nowMs = nowMs)
    }

    fun clear(cacheDir: File) {
        synchronized(fileLock) {
            runCatching { File(cacheDir, FILE_NAME).delete() }
            runCatching { File(cacheDir, "$FILE_NAME.tmp").delete() }
        }
    }

    internal fun encode(accountKey: String, items: List<VideoItem>, savedAtMs: Long): String {
        val sb = StringBuilder(items.size * 220 + 64)
        sb.append(FORMAT_VERSION).append('\t')
            .append(escape(accountKey.ifBlank { "guest" })).append('\t')
            .append(savedAtMs).append('\n')
        items.take(MAX_ITEMS).forEach { it ->
            sb.append(escape(it.bvid)).append('\t')
                .append(it.aid).append('\t')
                .append(it.cid).append('\t')
                .append(escape(it.title)).append('\t')
                .append(escape(it.coverUrl)).append('\t')
                .append(escape(it.author)).append('\t')
                .append(it.durationSec).append('\t')
                .append(it.viewCount).append('\t')
                .append(it.progressSec).append('\t')
                .append(it.roomId).append('\t')
                .append(it.seasonId).append('\t')
                .append(it.upMid).append('\t')
                .append(escape(it.avatarUrl)).append('\t')
                .append(escape(it.recommendReason)).append('\t')
                .append(it.pubDateSec).append('\n')
        }
        return sb.toString()
    }

    internal fun decode(
        raw: String,
        expectedAccountKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Snapshot? {
        if (raw.isBlank()) return null
        val len = raw.length
        var pos = 0
        var savedAtMs = 0L
        var headerParsed = false
        val normalizedExpected = expectedAccountKey.ifBlank { "guest" }
        var result: ArrayList<VideoItem>? = null

        while (pos < len) {
            val nl = raw.indexOf('\n', pos)
            val lineStart = pos
            val rawEnd = if (nl >= 0) nl else len
            pos = if (nl >= 0) nl + 1 else len
            val lineEnd = if (rawEnd > lineStart && raw[rawEnd - 1] == '\r') rawEnd - 1 else rawEnd
            if (lineEnd == lineStart) continue
            val line = raw.substring(lineStart, lineEnd)

            if (!headerParsed) {
                val header = line.split('\t')
                if (header.size != 3 || header[0] != FORMAT_VERSION) return null
                val storedAccount = unescape(header[1])
                if (storedAccount != normalizedExpected) return null
                savedAtMs = header[2].toLongOrNull() ?: return null
                if (savedAtMs <= 0L || nowMs < savedAtMs - 60_000L || nowMs - savedAtMs > TTL_MS) return null
                headerParsed = true
                result = ArrayList(MAX_ITEMS)
                continue
            }

            val cols = line.split('\t')
            if (cols.size != 15) continue
            val bvid = unescape(cols[0])
            if (bvid.isBlank()) continue
            val list = result ?: return null
            list.add(
                VideoItem(
                    bvid = bvid,
                    aid = cols[1].toLongOrNull() ?: 0L,
                    cid = cols[2].toLongOrNull() ?: 0L,
                    title = unescape(cols[3]),
                    coverUrl = unescape(cols[4]),
                    author = unescape(cols[5]),
                    durationSec = cols[6].toIntOrNull() ?: 0,
                    viewCount = cols[7].toLongOrNull() ?: 0L,
                    progressSec = cols[8].toIntOrNull() ?: 0,
                    roomId = cols[9].toLongOrNull() ?: 0L,
                    seasonId = cols[10].toLongOrNull() ?: 0L,
                    upMid = cols[11].toLongOrNull() ?: 0L,
                    avatarUrl = unescape(cols[12]),
                    recommendReason = unescape(cols[13]),
                    pubDateSec = cols[14].toLongOrNull() ?: 0L
                )
            )
            if (list.size >= MAX_ITEMS) break
        }
        val items = result ?: return null
        return if (items.isEmpty()) null else Snapshot(items = items, savedAtMs = savedAtMs)
    }

    private fun escape(value: String): String {
        if (value.isEmpty()) return ""
        var needsEscape = false
        for (i in value.indices) {
            val ch = value[i]
            if (ch == '\\' || ch == '\t' || ch == '\n' || ch == '\r') {
                needsEscape = true
                break
            }
        }
        if (!needsEscape) return value
        val sb = StringBuilder(value.length + 4)
        for (i in value.indices) {
            val ch = value[i]
            when (ch) {
                '\\' -> sb.append("\\\\")
                '\t' -> sb.append("\\t")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun unescape(value: String): String {
        if (!value.contains('\\')) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> sb.append('\\')
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    else -> sb.append(value[i + 1])
                }
                i += 2
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }
}
