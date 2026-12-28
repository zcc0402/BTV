package com.bililitetv.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ReleaseInfo(
    val versionName: String,
    val notes: String,
    val apkUrl: String,
    val assetName: String,
    val assetSizeBytes: Long = 0L,
    val verifiedRouteLabel: String = "",
    val verifiedDownloadUrl: String = ""
)

data class DownloadProgress(
    val percent: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val routeLabel: String,
    val statusMessage: String
)

/**
 * Checks GitHub Releases for newer APK versions, races multiple HTTPS mirrors by real throughput,
 * downloads with BT/IDM-style multi-thread HTTP Range chunking and automatic stall failover,
 * verifies APK integrity, and invokes the Android TV installer.
 */
object UpdateManager {

    private const val MIN_VALID_APK_BYTES = 100_000L
    private const val MAX_VALID_APK_BYTES = 150L * 1024L * 1024L
    private const val MIN_MULTITHREAD_BYTES = 512L * 1024L
    private const val PROBE_SAMPLE_BYTES = 64 * 1024 // 64 KB real throughput probe
    private const val CHUNK_WORKER_COUNT = 4
    private const val TARGET_CHUNK_COUNT = 6
    private const val GITHUB_PREFIX = "https://github.com/"

    private data class RouteProbeResult(
        val label: String,
        val url: String,
        val speedBytesPerSec: Long,
        val totalBytes: Long,
        val supportsRange: Boolean
    )

    private data class ChunkTask(
        val index: Int,
        val start: Long,
        val end: Long,
        var written: Long = 0L,
        var attempts: Int = 0
    )

    private val sharedPool: ConnectionPool by lazy {
        ConnectionPool(16, 2, TimeUnit.MINUTES)
    }

    private val sharedDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedPool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    private val chunkClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("0.0.0")
    }

    private val noRedirectClient: OkHttpClient by lazy {
        com.bililitetv.BiliApp.httpClient.sharedBaseClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun checkLatestReleaseViaWebRedirect(context: Context, cleanRepo: String): ReleaseInfo? {
        val latestPageUrl = "https://github.com/$cleanRepo/releases/latest"
        val location = runCatching {
            val req = Request.Builder()
                .url(latestPageUrl)
                .header("User-Agent", "Mozilla/5.0 (Android TV)")
                .head()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                resp.header("Location").orEmpty()
            }
        }.getOrDefault("")

        val rawTag = location.substringAfter("/releases/tag/", "").substringBefore("?").substringBefore("#").trim()
        if (rawTag.isBlank()) return null

        val tag = rawTag.removePrefix("v").removePrefix("V").trim()
        val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
        if (tag.isBlank() || !isNewerVersion(tag, current)) return null

        val apkUrl = "https://github.com/$cleanRepo/releases/download/$rawTag/app-release.apk"
        val notes = runCatching {
            val noteReq = Request.Builder()
                .url("https://raw.githubusercontent.com/$cleanRepo/$rawTag/RELEASE_NOTES.md")
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()
            probeClient.newCall(noteReq).execute().use { r ->
                if (r.isSuccessful) r.body?.string().orEmpty().trim() else ""
            }
        }.getOrDefault("").ifBlank { "发现新版本 v$tag（常规改进与问题修复）" }.take(800)

        return ReleaseInfo(
            versionName = tag,
            notes = notes,
            apkUrl = apkUrl,
            assetName = "app-release.apk",
            assetSizeBytes = 0L
        )
    }

    private val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val apiCheckClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    internal fun parseVersionNameFromGradle(gradleText: String): String {
        val m = Regex("versionName\\s*=\\s*\"([^\"]+)\"").find(gradleText) ?: return ""
        return m.groupValues.getOrNull(1).orEmpty().removePrefix("v").removePrefix("V").trim()
    }

    private fun checkLatestReleaseViaMirroredGradle(context: Context, cleanRepo: String): ReleaseInfo? {
        val rawUrl = "https://raw.githubusercontent.com/$cleanRepo/main/app/build.gradle.kts"
        val mirrorUrls = listOf(
            "https://gh-proxy.com/$rawUrl",
            "https://edgeone.gh-proxy.com/$rawUrl",
            "https://wget.la/$rawUrl"
        )
        for (url in mirrorUrls) {
            val tag = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "BTV-Updater")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) "" else parseVersionNameFromGradle(resp.body?.string().orEmpty())
                }
            }.getOrDefault("")
            if (tag.isNotBlank()) {
                val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
                if (!isNewerVersion(tag, current)) return null
                return ReleaseInfo(
                    versionName = tag,
                    notes = "发现新版本 v$tag（通过加速镜像检测到更新）",
                    apkUrl = "https://github.com/$cleanRepo/releases/download/v$tag/app-release.apk",
                    assetName = "app-release.apk",
                    assetSizeBytes = 0L
                )
            }
        }
        return null
    }

    /**
     * Ordered HTTPS download candidates: verified fast CDN/proxy mirrors + direct GitHub Release.
     */
    fun buildDownloadCandidates(directUrl: String): List<Pair<String, String>> {
        val clean = directUrl.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) return emptyList()
        val list = mutableListOf<Pair<String, String>>()
        if (clean.startsWith(GITHUB_PREFIX, ignoreCase = true)) {
            list.add("EdgeOne 加速" to "https://edgeone.gh-proxy.com/$clean")
            list.add("加速镜像 1" to "https://gh-proxy.com/$clean")
            list.add("加速镜像 2" to "https://gh.nxnow.top/$clean")
            list.add("加速镜像 3" to "https://wget.la/$clean")
            list.add("加速镜像 4" to "https://gh-proxy.org/$clean")
            list.add("加速镜像 5" to "https://ghproxy.net/$clean")
        }
        list.add("直连 GitHub" to clean)
        return list
    }

    fun orderCandidatesWithVerified(release: ReleaseInfo): List<Pair<String, String>> {
        val base = buildDownloadCandidates(release.apkUrl)
        if (release.verifiedDownloadUrl.isBlank()) return base
        val verifiedPair = (release.verifiedRouteLabel.ifBlank { "已探活线路" }) to release.verifiedDownloadUrl
        return listOf(verifiedPair) + base.filterNot { it.second == release.verifiedDownloadUrl }
    }

    /**
     * Truly concurrent racing across all HTTPS candidates: the FIRST route that passes
     * magic-byte APK verification wins immediately without waiting for slower routes.
     */
    suspend fun probeBestDownloadRoute(release: ReleaseInfo): Pair<String, String>? = withContext(Dispatchers.IO) {
        val candidates = buildDownloadCandidates(release.apkUrl)
        val ranked = probeAndRankRoutes(candidates)
        val best = ranked.firstOrNull() ?: return@withContext null
        best.label to best.url
    }

    /**
     * Concurrently races all candidate routes with a 64KB sample to measure real throughput
     * and Range (HTTP 206) support. Waits for the first healthy route + up to 900ms to collect
     * peer mirrors so multi-thread chunking can swarm across the fastest routes.
     */
    private suspend fun probeAndRankRoutes(candidates: List<Pair<String, String>>): List<RouteProbeResult> =
        withContext(Dispatchers.IO) {
            if (candidates.isEmpty()) return@withContext emptyList()
            coroutineScope {
                val channel = Channel<RouteProbeResult?>(candidates.size)
                val jobs = candidates.map { (label, url) ->
                    launch {
                        val res = probeSingleRoute(label, url, sampleBytes = PROBE_SAMPLE_BYTES)
                        channel.trySend(res)
                    }
                }
                val valid = mutableListOf<RouteProbeResult>()
                var received = 0
                // Wait up to 3.5s for the first valid route, then 600ms for faster peers to join
                val deadlineAll = SystemClock.elapsedRealtime() + 3500L
                var extraWindowDeadline = Long.MAX_VALUE
                while (received < candidates.size) {
                    val now = SystemClock.elapsedRealtime()
                    val remaining = (minOf(deadlineAll, extraWindowDeadline) - now).coerceAtLeast(0L)
                    if (remaining <= 0L) break
                    val next = withTimeoutOrNull(remaining) { channel.receive() } ?: break
                    received++
                    if (next != null) {
                        valid.add(next)
                        if (valid.size == 1) {
                            extraWindowDeadline = SystemClock.elapsedRealtime() + 600L
                        }
                    }
                }
                jobs.forEach { it.cancel() }
                channel.close()
                valid.sortedByDescending { it.speedBytesPerSec }
            }
        }

    private fun probeSingleRoute(label: String, url: String, sampleBytes: Int): RouteProbeResult? {
        return runCatching {
            val startNs = SystemClock.elapsedRealtimeNanos()
            val endByte = (sampleBytes - 1).coerceAtLeast(3)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "BTV-Updater")
                .header("Range", "bytes=0-$endByte")
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) return@use null
                val supportsRange = resp.code == 206
                val totalBytes = parseTotalBytesFromResponse(resp.code, resp.header("Content-Range"), resp.body?.contentLength() ?: -1L)
                val stream = resp.body?.byteStream() ?: return@use null
                val buf = ByteArray(8192)
                val magic = ByteArray(4)
                var magicFilled = 0
                var readTotal = 0
                while (readTotal < sampleBytes) {
                    val toRead = minOf(buf.size, sampleBytes - readTotal)
                    val n = stream.read(buf, 0, toRead)
                    if (n <= 0) break
                    if (magicFilled < 4) {
                        val copyLen = minOf(4 - magicFilled, n)
                        System.arraycopy(buf, 0, magic, magicFilled, copyLen)
                        magicFilled += copyLen
                    }
                    readTotal += n
                }
                if (magicFilled < 4 ||
                    magic[0] != 0x50.toByte() ||
                    magic[1] != 0x4B.toByte() ||
                    magic[2] != 0x03.toByte() ||
                    magic[3] != 0x04.toByte()
                ) {
                    return@use null
                }
                val elapsedSec = ((SystemClock.elapsedRealtimeNanos() - startNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                val speed = (readTotal / elapsedSec).toLong().coerceAtLeast(1L)
                RouteProbeResult(
                    label = label,
                    url = url,
                    speedBytesPerSec = speed,
                    totalBytes = totalBytes,
                    supportsRange = supportsRange
                )
            }
        }.getOrNull()
    }

    private fun parseTotalBytesFromResponse(code: Int, contentRange: String?, contentLength: Long): Long {
        if (code == 206 && !contentRange.isNullOrBlank()) {
            // Format: bytes 0-65535/2331576
            val slashIdx = contentRange.lastIndexOf('/')
            if (slashIdx > 0) {
                val totalStr = contentRange.substring(slashIdx + 1).trim()
                val parsed = totalStr.toLongOrNull()
                if (parsed != null && parsed > 0L) return parsed
            }
        }
        return if (code == 200 && contentLength > 0L) contentLength else 0L
    }

    suspend fun checkLatestRelease(
        context: Context,
        githubRepo: String,
        requireReachableApk: Boolean = true
    ): ReleaseInfo? {
        val info = checkLatestReleaseResult(context, githubRepo).getOrNull() ?: return null
        val verified = probeBestDownloadRoute(info)
        if (verified != null) {
            return info.copy(verifiedRouteLabel = verified.first, verifiedDownloadUrl = verified.second)
        }
        return if (requireReachableApk) null else info
    }

    suspend fun checkLatestReleaseResult(context: Context, githubRepo: String): Result<ReleaseInfo?> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanRepo = githubRepo.trim().removePrefix(GITHUB_PREFIX).trim('/')
                if (!cleanRepo.contains('/')) return@runCatching null

                val url = "https://api.github.com/repos/$cleanRepo/releases/latest"
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "BTV-Updater")
                    .get()
                    .build()

                val apiResp = runCatching { apiCheckClient.newCall(req).execute() }.getOrNull()
                if (apiResp == null || !apiResp.isSuccessful) {
                    val code = apiResp?.code ?: -1
                    apiResp?.close()
                    CrashLogger.logError("UPDATE", "GitHub API check HTTP $code for $cleanRepo, falling back to redirect/mirror")
                    val fallback = checkLatestReleaseViaWebRedirect(context, cleanRepo)
                        ?: checkLatestReleaseViaMirroredGradle(context, cleanRepo)
                    if (fallback != null) return@runCatching fallback
                    if (code == 403 || code == 429) {
                        return@runCatching null
                    }
                    throw IllegalStateException("GitHub 接口返回 HTTP $code")
                }
                apiResp.use { resp ->
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val tag = root.optString("tag_name").removePrefix("v").removePrefix("V").trim()
                    val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
                    if (tag.isBlank() || !isNewerVersion(tag, current)) return@runCatching null

                    val assets = root.optJSONArray("assets") ?: return@runCatching null
                    var bestUrl = ""
                    var bestName = ""
                    var bestSize = 0L
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        val dlUrl = a.optString("browser_download_url")
                        if (name.endsWith(".apk", ignoreCase = true) && dlUrl.startsWith("https://", ignoreCase = true)) {
                            bestUrl = dlUrl
                            bestName = name
                            bestSize = a.optLong("size", 0L)
                            if (name.contains("release", ignoreCase = true)) break
                        }
                    }
                    if (bestUrl.isBlank()) return@runCatching null
                    ReleaseInfo(
                        versionName = tag,
                        notes = root.optString("body").ifBlank { "常规改进与问题修复" }.take(800),
                        apkUrl = bestUrl,
                        assetName = bestName,
                        assetSizeBytes = bestSize
                    )
                }
            }
        }

    suspend fun downloadAndInstall(
        context: Context,
        release: ReleaseInfo,
        onProgress: (DownloadProgress) -> Unit = {}
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                withContext(Dispatchers.Main) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    context.startActivity(permIntent)
                }
                return@withContext Result.failure(
                    IllegalStateException("请先在系统设置允许 BTV 安装未知来源应用，然后重试更新")
                )
            }

            val dir = File(context.cacheDir, "updates")
            if (!dir.exists()) dir.mkdirs()
            val safeVer = release.versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
            val apkFile = File(dir, "update_${safeVer}.apk")
            val tmpFile = File(dir, "update_${safeVer}.apk.tmp")
            dir.listFiles()?.filter {
                (it.name.endsWith(".apk") || it.name.endsWith(".tmp")) && it.name != apkFile.name
            }?.forEach {
                runCatching { it.delete() }
            }

            val baseCandidates = orderCandidatesWithVerified(release)
            if (baseCandidates.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("更新包地址无效（仅允许 HTTPS）"))
            }

            withContext(Dispatchers.Main) {
                onProgress(
                    DownloadProgress(
                        percent = 0,
                        downloadedBytes = 0L,
                        totalBytes = release.assetSizeBytes,
                        speedBytesPerSec = 0L,
                        routeLabel = "智能测速中",
                        statusMessage = "正在并发测速 ${baseCandidates.size} 条加速线路…"
                    )
                )
            }
            val rankedRoutes = probeAndRankRoutes(baseCandidates)
            val resolvedTotalBytes = rankedRoutes.firstOrNull { it.totalBytes > 0L }?.totalBytes
                ?: release.assetSizeBytes
            val rangeRoutes = rankedRoutes.filter { it.supportsRange }

            var lastError: Throwable? = null
            var downloadedOk = false

            // 1. Primary: BT/IDM-style 4-thread parallel Range chunk download across fastest mirrors
            if (rangeRoutes.isNotEmpty() && resolvedTotalBytes >= MIN_MULTITHREAD_BYTES && resolvedTotalBytes <= MAX_VALID_APK_BYTES) {
                try {
                    downloadMultiThread(
                        routes = rangeRoutes,
                        totalBytes = resolvedTotalBytes,
                        tmpFile = tmpFile,
                        onProgress = onProgress
                    )
                    downloadedOk = true
                } catch (ce: CancellationException) {
                    runCatching { tmpFile.delete() }
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { tmpFile.delete() }
                    CrashLogger.logError("UPDATE", "Multi-thread chunk download failed, falling back to single-stream: ${t.message}")
                }
            }

            // 2. Fallback: Speed-ordered single-stream download with stall detection & auto route switch
            if (!downloadedOk) {
                val orderedFallback: List<Pair<String, String>> = if (rankedRoutes.isNotEmpty()) {
                    val rankedPairs = rankedRoutes.map { it.label to it.url }
                    val rankedUrls = rankedPairs.mapTo(HashSet()) { it.second }
                    rankedPairs + baseCandidates.filterNot { it.second in rankedUrls }
                } else {
                    baseCandidates
                }

                for ((idx, pair) in orderedFallback.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val (routeLabel, candidateUrl) = pair
                    val connectMsg = if (idx == 0) {
                        "正在通过最优线路 $routeLabel 下载…"
                    } else {
                        "上一线路慢或超时，已切换至 $routeLabel…"
                    }
                    withContext(Dispatchers.Main) {
                        onProgress(
                            DownloadProgress(
                                percent = 0,
                                downloadedBytes = 0L,
                                totalBytes = resolvedTotalBytes,
                                speedBytesPerSec = 0L,
                                routeLabel = routeLabel,
                                statusMessage = connectMsg
                            )
                        )
                    }
                    try {
                        downloadSingleCandidate(
                            url = candidateUrl,
                            routeLabel = routeLabel,
                            expectedSize = resolvedTotalBytes,
                            tmpFile = tmpFile,
                            allowSlowFailover = idx < orderedFallback.lastIndex,
                            onProgress = onProgress
                        )
                        downloadedOk = true
                        break
                    } catch (ce: CancellationException) {
                        runCatching { tmpFile.delete() }
                        throw ce
                    } catch (t: Throwable) {
                        lastError = t
                        runCatching { tmpFile.delete() }
                        CrashLogger.logError("UPDATE", "Route [$routeLabel] failed: ${t.message}")
                    }
                }
            }

            if (!downloadedOk) {
                val reason = when (lastError) {
                    is SocketTimeoutException -> "所有线路连接均超时，请检查电视网络或稍后再试"
                    is IOException -> "网络波动导致下载中断（${lastError.message ?: "连接失败"}）"
                    else -> lastError?.message ?: "下载失败"
                }
                return@withContext Result.failure(IllegalStateException(reason))
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tmpFile.renameTo(apkFile)) {
                tmpFile.copyTo(apkFile, overwrite = true)
                tmpFile.delete()
            }

            withContext(Dispatchers.Main) {
                onProgress(
                    DownloadProgress(
                        percent = 100,
                        downloadedBytes = apkFile.length(),
                        totalBytes = apkFile.length(),
                        speedBytesPerSec = 0L,
                        routeLabel = "校验通过",
                        statusMessage = "APK 校验完成，正在唤起系统安装器…"
                    )
                )
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(installIntent)
            }
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * BT/IDM-style parallel HTTP Range chunk download:
     * - Pre-allocates target file via RandomAccessFile
     * - Splits file into 6 dynamic chunks pulled by 4 concurrent workers
     * - Rotates across top fastest mirrors + auto-fails over stalled chunks to alternate mirrors
     */
    private suspend fun downloadMultiThread(
        routes: List<RouteProbeResult>,
        totalBytes: Long,
        tmpFile: File,
        onProgress: (DownloadProgress) -> Unit
    ) {
        if (tmpFile.exists()) tmpFile.delete()
        RandomAccessFile(tmpFile, "rw").use { it.setLength(totalBytes) }

        val chunkCount = TARGET_CHUNK_COUNT.coerceAtLeast(CHUNK_WORKER_COUNT)
        val chunkSize = (totalBytes + chunkCount - 1L) / chunkCount
        val queue = ConcurrentLinkedQueue<ChunkTask>()
        var offset = 0L
        var idx = 0
        while (offset < totalBytes) {
            val end = minOf(offset + chunkSize - 1L, totalBytes - 1L)
            queue.add(ChunkTask(index = idx++, start = offset, end = end))
            offset = end + 1L
        }

        val swarmRoutes = routes.take(3)
        val routeLabel = if (swarmRoutes.size > 1) {
            "${CHUNK_WORKER_COUNT}线程多源 · ${swarmRoutes.first().label}"
        } else {
            "${CHUNK_WORKER_COUNT}线程并发 · ${swarmRoutes.first().label}"
        }

        val totalDownloaded = AtomicLong(0L)
        val routeCursor = AtomicInteger(0)
        val lastEmitMs = AtomicLong(0L)
        val lastSampleMs = AtomicLong(SystemClock.elapsedRealtime())
        val lastSampleBytes = AtomicLong(0L)
        val smoothSpeed = AtomicLong(0L)
        val startMs = SystemClock.elapsedRealtime()

        suspend fun emitProgress(force: Boolean = false) {
            val nowMs = SystemClock.elapsedRealtime()
            val prevEmit = lastEmitMs.get()
            if (!force && nowMs - prevEmit < 160L) return
            if (!force && !lastEmitMs.compareAndSet(prevEmit, nowMs)) return
            val downloaded = totalDownloaded.get().coerceAtMost(totalBytes)
            val prevSampleMs = lastSampleMs.get()
            if (nowMs - prevSampleMs >= 600L && lastSampleMs.compareAndSet(prevSampleMs, nowMs)) {
                val prevBytes = lastSampleBytes.getAndSet(downloaded)
                val deltaBytes = (downloaded - prevBytes).coerceAtLeast(0L)
                val instSpeed = ((deltaBytes * 1000L) / (nowMs - prevSampleMs).coerceAtLeast(1L))
                val prevSmooth = smoothSpeed.get()
                val nextSmooth = if (prevSmooth <= 0L) instSpeed else (prevSmooth * 4 + instSpeed * 6) / 10
                smoothSpeed.set(nextSmooth)
            }
            val displaySpeed = smoothSpeed.get().takeIf { it > 0L }
                ?: ((downloaded * 1000L) / (nowMs - startMs).coerceAtLeast(250L))
            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
            withContext(Dispatchers.Main) {
                onProgress(
                    DownloadProgress(
                        percent = pct,
                        downloadedBytes = downloaded,
                        totalBytes = totalBytes,
                        speedBytesPerSec = displaySpeed,
                        routeLabel = routeLabel,
                        statusMessage = "正在通过 $routeLabel 高速下载…"
                    )
                )
            }
        }

        emitProgress(force = true)

        coroutineScope {
            val workers = (0 until CHUNK_WORKER_COUNT).map { workerId ->
                async(Dispatchers.IO) {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val task = queue.poll() ?: break
                        var completed = false
                        var chunkErr: Throwable? = null
                        val maxRetries = maxOf(3, swarmRoutes.size * 2)

                        while (!completed && task.attempts < maxRetries) {
                            currentCoroutineContext().ensureActive()
                            val route = swarmRoutes[(workerId + task.attempts + routeCursor.getAndIncrement()) % swarmRoutes.size]
                            task.attempts++
                            val reqStart = task.start + task.written
                            if (reqStart > task.end) {
                                completed = true
                                break
                            }
                            try {
                                val req = Request.Builder()
                                    .url(route.url)
                                    .header("User-Agent", "BTV-Updater")
                                    .header("Range", "bytes=$reqStart-${task.end}")
                                    .get()
                                    .build()

                                chunkClient.newCall(req).execute().use { resp ->
                                    if (resp.code != 206) {
                                        throw IOException("分片请求未返回 206 (HTTP ${resp.code})")
                                    }
                                    val body = resp.body ?: throw IOException("分片响应为空")
                                    val expectedRemaining = task.end - reqStart + 1L
                                    var chunkSessionRead = 0L
                                    val chunkStartMs = SystemClock.elapsedRealtime()
                                    val buf = ByteArray(16 * 1024)

                                    RandomAccessFile(tmpFile, "rw").use { raf ->
                                        raf.seek(reqStart)
                                        body.byteStream().use { input ->
                                            while (chunkSessionRead < expectedRemaining) {
                                                currentCoroutineContext().ensureActive()
                                                val maxToRead = minOf(buf.size.toLong(), expectedRemaining - chunkSessionRead).toInt()
                                                val n = input.read(buf, 0, maxToRead)
                                                if (n <= 0) break
                                                raf.write(buf, 0, n)
                                                chunkSessionRead += n
                                                task.written += n
                                                totalDownloaded.addAndGet(n.toLong())
                                                emitProgress(force = false)

                                                // Stall detection: if this chunk stalls below 100 KB/s after 2.5s, failover to another mirror
                                                val elapsedMs = SystemClock.elapsedRealtime() - chunkStartMs
                                                if (swarmRoutes.size > 1 && elapsedMs > 2500L) {
                                                    val chunkSpeed = (chunkSessionRead * 1000L) / elapsedMs
                                                    if (chunkSpeed < 100 * 1024L) {
                                                        throw IOException("分片限速 (${chunkSpeed / 1024}KB/s)，切换镜像接力")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (task.start + task.written - 1L >= task.end) {
                                        completed = true
                                    } else {
                                        throw IOException("分片提前断开，尝试断点续传")
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                chunkErr = t
                                CrashLogger.logError("UPDATE", "Chunk #${task.index} on [${route.label}] retry ${task.attempts}: ${t.message}")
                            }
                        }

                        if (!completed) {
                            throw chunkErr ?: IOException("分片 #${task.index} 下载失败")
                        }
                    }
                }
            }
            workers.awaitAll()
        }

        // Strict final verification: exact size + ZIP/APK magic header PK\x03\x04
        val finalLen = tmpFile.length()
        if (finalLen != totalBytes || totalDownloaded.get() < totalBytes) {
            throw IllegalStateException("多线程分片合并体积不完整 ($finalLen / $totalBytes 字节)")
        }
        verifyApkMagicHeader(tmpFile)
    }

    private fun verifyApkMagicHeader(file: File) {
        if (file.length() < MIN_VALID_APK_BYTES) {
            throw IllegalStateException("安装包体积过小，可能已损坏")
        }
        val magic = ByteArray(4)
        file.inputStream().use { input ->
            var filled = 0
            while (filled < 4) {
                val n = input.read(magic, filled, 4 - filled)
                if (n <= 0) break
                filled += n
            }
            if (filled < 4 ||
                magic[0] != 0x50.toByte() ||
                magic[1] != 0x4B.toByte() ||
                magic[2] != 0x03.toByte() ||
                magic[3] != 0x04.toByte()
            ) {
                throw IllegalStateException("安装包校验失败，文件可能已损坏")
            }
        }
    }

    private suspend fun downloadSingleCandidate(
        url: String,
        routeLabel: String,
        expectedSize: Long,
        tmpFile: File,
        allowSlowFailover: Boolean = true,
        onProgress: (DownloadProgress) -> Unit
    ) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "BTV-Updater")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("安装包为空")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedSize
            var readTotal = 0L
            val magic = ByteArray(4)
            var magicFilled = 0
            val startMs = SystemClock.elapsedRealtime()
            var firstByteMs = 0L
            var lastEmitMs = 0L

            body.byteStream().use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (magicFilled < 4) {
                            val copyLen = minOf(4 - magicFilled, n)
                            System.arraycopy(buf, 0, magic, magicFilled, copyLen)
                            magicFilled += copyLen
                        }
                        if (firstByteMs == 0L) firstByteMs = SystemClock.elapsedRealtime()
                        readTotal += n
                        if (readTotal > MAX_VALID_APK_BYTES) {
                            throw IllegalStateException("安装包体积异常超过上限")
                        }
                        output.write(buf, 0, n)

                        val nowMs = SystemClock.elapsedRealtime()
                        val elapsedMs = nowMs - startMs
                        // Fast stall guard: switch route if single stream crawls under 150 KB/s after 2.0s
                        if (allowSlowFailover && elapsedMs > 2000L) {
                            val avgSpeed = (readTotal * 1000L) / elapsedMs
                            if (avgSpeed < 150 * 1024L && (total <= 0L || readTotal < total * 85 / 100)) {
                                throw IOException("当前线路速率过低 (${avgSpeed / 1024}KB/s)，秒切备用线路")
                            }
                        }

                        if (nowMs - lastEmitMs >= 160L || (total > 0L && readTotal >= total)) {
                            lastEmitMs = nowMs
                            val transferMs = (nowMs - (if (firstByteMs > 0L) firstByteMs else startMs)).coerceAtLeast(150L)
                            val speed = (readTotal * 1000L) / transferMs
                            val pct = if (total > 0L) ((readTotal * 100L) / total).toInt().coerceIn(0, 99) else 0
                            withContext(Dispatchers.Main) {
                                onProgress(
                                    DownloadProgress(
                                        percent = pct,
                                        downloadedBytes = readTotal,
                                        totalBytes = total,
                                        speedBytesPerSec = speed,
                                        routeLabel = routeLabel,
                                        statusMessage = "正在通过 $routeLabel 下载更新…"
                                    )
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (body.contentLength() > 0L && readTotal != body.contentLength()) {
                throw IllegalStateException("安装包下载不完整（$readTotal / ${body.contentLength()} 字节）")
            }
            if (readTotal < MIN_VALID_APK_BYTES ||
                magicFilled < 4 ||
                magic[0] != 0x50.toByte() ||
                magic[1] != 0x4B.toByte() ||
                magic[2] != 0x03.toByte() ||
                magic[3] != 0x04.toByte()
            ) {
                throw IllegalStateException("安装包校验失败，文件可能已损坏")
            }
        }
    }

    internal fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
