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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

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
 * Checks GitHub Releases via concurrent API + CDN mirror racing (sub-second in China),
 * downloads APK via zero-waste concurrent full-stream racing (first mirror to stream 128KB
 * wins and finishes on the same warm TCP connection while canceling all slower mirrors),
 * verifies APK integrity, and invokes the Android TV installer.
 */
object UpdateManager {

    private const val MIN_VALID_APK_BYTES = 100_000L
    private const val MAX_VALID_APK_BYTES = 150L * 1024L * 1024L
    private const val RACE_HEAD_BYTES = 128 * 1024 // 128 KB real throughput win threshold
    private const val RACE_TIMEOUT_MS = 12_000L
    private const val STALL_CHECK_DELAY_MS = 2500L
    private const val STALL_MIN_BYTES_PER_SEC = 120L * 1024L
    private const val GITHUB_PREFIX = "https://github.com/"

    private class RaceWinner(
        val routeLabel: String,
        val url: String,
        val call: Call,
        val response: Response,
        val headBytes: ByteArray,
        val totalBytes: Long,
        val raceStartMs: Long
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
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val apiCheckClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val noRedirectClient: OkHttpClient by lazy {
        com.bililitetv.BiliApp.httpClient.sharedBaseClient.newBuilder()
            .dns(Dns.SYSTEM)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun getCurrentVersionName(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        }.getOrDefault("0.0.0")
    }

    internal fun parseVersionNameFromGradle(gradleText: String): String {
        val m = Regex("versionName\\s*=\\s*\"([^\"]+)\"").find(gradleText) ?: return ""
        return m.groupValues.getOrNull(1).orEmpty().removePrefix("v").removePrefix("V").trim()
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

        return ReleaseInfo(
            versionName = tag,
            notes = "发现新版本 v$tag（常规改进与问题修复）",
            apkUrl = "https://github.com/$cleanRepo/releases/download/$rawTag/app-release.apk",
            assetName = "app-release.apk",
            assetSizeBytes = 0L
        )
    }

    private fun fetchReleaseFromGithubApi(
        context: Context,
        cleanRepo: String,
        activeCalls: CopyOnWriteArrayList<Call>? = null
    ): Result<ReleaseInfo?> {
        return runCatching {
            val url = "https://api.github.com/repos/$cleanRepo/releases/latest"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()
            val call = apiCheckClient.newCall(req)
            activeCalls?.add(call)
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("GitHub API HTTP ${resp.code}")
                }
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

    private fun fetchReleaseFromGradleMirror(
        context: Context,
        cleanRepo: String,
        mirrorPrefix: String,
        activeCalls: CopyOnWriteArrayList<Call>? = null
    ): Result<ReleaseInfo?> {
        return runCatching {
            val rawUrl = "https://raw.githubusercontent.com/$cleanRepo/main/app/build.gradle.kts"
            val req = Request.Builder()
                .url("$mirrorPrefix$rawUrl")
                .header("User-Agent", "BTV-Updater")
                .get()
                .build()
            val call = probeClient.newCall(req)
            activeCalls?.add(call)
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Mirror HTTP ${resp.code}")
                val tag = parseVersionNameFromGradle(resp.body?.string().orEmpty())
                if (tag.isBlank()) throw IOException("Mirror versionName empty")
                val current = getCurrentVersionName(context).removePrefix("v").removePrefix("V").trim()
                if (!isNewerVersion(tag, current)) return@runCatching null
                ReleaseInfo(
                    versionName = tag,
                    notes = "发现新版本 v$tag（常规改进与问题修复）",
                    apkUrl = "https://github.com/$cleanRepo/releases/download/v$tag/app-release.apk",
                    assetName = "app-release.apk",
                    assetSizeBytes = 0L
                )
            }
        }
    }

    /**
     * Ordered HTTPS download candidates: verified high-speed CDN mirrors (1–4.7 MB/s) + direct GitHub fallback.
     */
    fun buildDownloadCandidates(directUrl: String): List<Pair<String, String>> {
        val clean = directUrl.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) return emptyList()
        val list = mutableListOf<Pair<String, String>>()
        if (clean.startsWith(GITHUB_PREFIX, ignoreCase = true)) {
            list.add("主加速镜像" to "https://gh-proxy.org/$clean")
            list.add("高速镜像 1" to "https://gh-proxy.com/$clean")
            list.add("EdgeOne 加速" to "https://edgeone.gh-proxy.com/$clean")
            list.add("香港加速镜像" to "https://hk.gh-proxy.com/$clean")
            list.add("CDN 加速镜像" to "https://cdn.gh-proxy.com/$clean")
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
     * Lightweight concurrent probe returning the first route that serves valid APK magic bytes.
     * Kept for callers that explicitly want a pre-check without downloading.
     */
    suspend fun probeBestDownloadRoute(release: ReleaseInfo): Pair<String, String>? = withContext(Dispatchers.IO) {
        val candidates = buildDownloadCandidates(release.apkUrl)
        if (candidates.isEmpty()) return@withContext null
        coroutineScope {
            val ch = Channel<Pair<String, String>?>(candidates.size)
            val activeCalls = CopyOnWriteArrayList<Call>()
            val jobs = candidates.map { (label, url) ->
                launch {
                    val ok = runCatching {
                        val req = Request.Builder()
                            .url(url)
                            .header("User-Agent", "BTV-Updater")
                            .header("Range", "bytes=0-3")
                            .get()
                            .build()
                        val call = probeClient.newCall(req)
                        activeCalls.add(call)
                        call.execute().use { resp ->
                            if (resp.code != 200 && resp.code != 206) return@use false
                            val stream = resp.body?.byteStream() ?: return@use false
                            val magic = ByteArray(4)
                            var filled = 0
                            while (filled < 4) {
                                val n = stream.read(magic, filled, 4 - filled)
                                if (n <= 0) break
                                filled += n
                            }
                            filled == 4 &&
                                magic[0] == 0x50.toByte() &&
                                magic[1] == 0x4B.toByte() &&
                                magic[2] == 0x03.toByte() &&
                                magic[3] == 0x04.toByte()
                        }
                    }.getOrDefault(false)
                    ch.trySend(if (ok) label to url else null)
                }
            }
            var winner: Pair<String, String>? = null
            try {
                var received = 0
                val deadline = SystemClock.elapsedRealtime() + 5000L
                while (received < candidates.size) {
                    val rem = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    if (rem <= 0L) break
                    val item = withTimeoutOrNull(rem) { ch.receive() } ?: break
                    received++
                    if (item != null) {
                        winner = item
                        break
                    }
                }
            } finally {
                activeCalls.forEach { runCatching { it.cancel() } }
                jobs.forEach { it.cancel() }
                ch.close()
            }
            winner
        }
    }

    suspend fun checkLatestRelease(
        context: Context,
        githubRepo: String,
        requireReachableApk: Boolean = true
    ): ReleaseInfo? {
        val info = checkLatestReleaseResult(context, githubRepo).getOrNull() ?: return null
        if (!requireReachableApk) return info
        val verified = probeBestDownloadRoute(info)
        return if (verified != null) {
            info.copy(verifiedRouteLabel = verified.first, verifiedDownloadUrl = verified.second)
        } else {
            null
        }
    }

    /**
     * Concurrently races GitHub API + 4 fast CDN gradle mirrors so version checks finish
     * in ~0.3–1.0s inside China instead of waiting 20–30s for direct GitHub timeouts.
     */
    suspend fun checkLatestReleaseResult(context: Context, githubRepo: String): Result<ReleaseInfo?> =
        withContext(Dispatchers.IO) {
            val cleanRepo = githubRepo.trim().removePrefix(GITHUB_PREFIX).trim('/')
            if (!cleanRepo.contains('/')) return@withContext Result.success(null)

            val mirrorPrefixes = listOf(
                "https://gh-proxy.org/",
                "https://gh-proxy.com/",
                "https://edgeone.gh-proxy.com/",
                "https://hk.gh-proxy.com/"
            )

            data class CheckOutcome(val fromApi: Boolean, val result: Result<ReleaseInfo?>)

            val outcome = coroutineScope {
                val totalSources = 1 + mirrorPrefixes.size
                val channel = Channel<CheckOutcome>(totalSources)
                val activeCalls = CopyOnWriteArrayList<Call>()
                val jobs = mutableListOf<kotlinx.coroutines.Job>()

                jobs += launch {
                    channel.trySend(CheckOutcome(fromApi = true, result = fetchReleaseFromGithubApi(context, cleanRepo, activeCalls)))
                }
                mirrorPrefixes.forEach { prefix ->
                    jobs += launch {
                        channel.trySend(CheckOutcome(fromApi = false, result = fetchReleaseFromGradleMirror(context, cleanRepo, prefix, activeCalls)))
                    }
                }

                var bestSuccess: Result<ReleaseInfo?>? = null
                var lastFailure: Throwable? = null
                try {
                    var received = 0
                    val overallDeadline = SystemClock.elapsedRealtime() + 6500L
                    var graceDeadline = Long.MAX_VALUE

                    while (received < totalSources) {
                        val rem = (minOf(overallDeadline, graceDeadline) - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                        if (rem <= 0L) break
                        val item = withTimeoutOrNull(rem) { channel.receive() } ?: break
                        received++
                        if (item.result.isSuccess) {
                            if (item.fromApi) {
                                bestSuccess = item.result
                                break
                            }
                            if (bestSuccess == null) {
                                bestSuccess = item.result
                                // Give GitHub API up to 350ms to deliver richer release notes, then return immediately
                                graceDeadline = SystemClock.elapsedRealtime() + 350L
                            }
                        } else {
                            lastFailure = item.result.exceptionOrNull()
                        }
                    }
                } finally {
                    activeCalls.forEach { runCatching { it.cancel() } }
                    jobs.forEach { it.cancel() }
                    channel.close()
                }
                bestSuccess ?: Result.failure(lastFailure ?: SocketTimeoutException("检查更新超时"))
            }

            if (outcome.isSuccess) return@withContext outcome
            ensureActive()

            // Final fallback: direct GitHub redirect
            val redirectFallback = runCatching { checkLatestReleaseViaWebRedirect(context, cleanRepo) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            if (redirectFallback != null) {
                return@withContext Result.success(redirectFallback)
            }
            outcome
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

            val cachedApkValid = isCachedApkReusable(apkFile, expectedSizeBytes = release.assetSizeBytes)

            if (!cachedApkValid) {
            val candidates = orderCandidatesWithVerified(release)
            if (candidates.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("更新包地址无效（仅允许 HTTPS）"))
            }

            withContext(Dispatchers.Main) {
                onProgress(
                    DownloadProgress(
                        percent = 0,
                        downloadedBytes = 0L,
                        totalBytes = release.assetSizeBytes,
                        speedBytesPerSec = 0L,
                        routeLabel = "全线路竞速",
                        statusMessage = "正在 ${candidates.size} 条高速线路并发抢跑下载…"
                    )
                )
            }

            val remaining = candidates.toMutableList()
            var lastError: Throwable? = null
            var downloadedOk = false

            // Up to 2 racing rounds: Round 1 races all fast routes directly; if winner stalls mid-stream,
            // Round 2 races the remaining routes without retrying the stalled one.
            var round = 0
            while (remaining.isNotEmpty() && !downloadedOk && round < 3) {
                currentCoroutineContext().ensureActive()
                round++
                val winner = try {
                    raceForFastestStream(remaining, release.assetSizeBytes)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    null
                }
                if (winner == null) break

                remaining.removeAll { it.second == winner.url }
                try {
                    finishWinnerStream(
                        winner = winner,
                        tmpFile = tmpFile,
                        allowSlowFailover = remaining.isNotEmpty(),
                        onProgress = onProgress
                    )
                    downloadedOk = true
                } catch (ce: CancellationException) {
                    runCatching { tmpFile.delete() }
                    throw ce
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { tmpFile.delete() }
                    CrashLogger.logError("UPDATE", "Winner route [${winner.routeLabel}] failed: ${t.message}")
                    if (remaining.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            onProgress(
                                DownloadProgress(
                                    percent = 0,
                                    downloadedBytes = 0L,
                                    totalBytes = release.assetSizeBytes,
                                    speedBytesPerSec = 0L,
                                    routeLabel = "切换备用线路",
                                    statusMessage = "主线路波动，正在并发切换其余 ${remaining.size} 条高速线路…"
                                )
                            )
                        }
                    }
                }
            }

            if (!downloadedOk) {
                val reason = when (lastError) {
                    is SocketTimeoutException -> "所有加速线路连接均超时，请检查电视网络或稍后再试"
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
     * Zero-waste concurrent racing: starts full GET requests on all candidates simultaneously.
     * Whichever route finishes buffering the first 128 KB with a valid APK magic header wins,
     * immediately cancels all losing calls, and hands its warm open HTTP stream to finishWinnerStream().
     */
    private suspend fun raceForFastestStream(
        candidates: List<Pair<String, String>>,
        fallbackTotalBytes: Long
    ): RaceWinner = coroutineScope {
        val winnerClaimed = AtomicBoolean(false)
        val activeCalls = CopyOnWriteArrayList<Call>()
        val resultChannel = Channel<RaceWinner?>(
            capacity = candidates.size,
            onUndeliveredElement = { undelivered ->
                undelivered?.let {
                    runCatching { it.response.close() }
                    runCatching { it.call.cancel() }
                }
            }
        )
        val raceStartMs = SystemClock.elapsedRealtime()

        val jobs = candidates.map { (label, url) ->
            launch(Dispatchers.IO) {
                var response: Response? = null
                var handedOff = false
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "BTV-Updater")
                        .get()
                        .build()
                    val call = client.newCall(req)
                    activeCalls.add(call)
                    response = call.execute()
                    if (!response.isSuccessful) {
                        resultChannel.trySend(null)
                        return@launch
                    }
                    val body = response.body
                    if (body == null) {
                        resultChannel.trySend(null)
                        return@launch
                    }
                    val total = body.contentLength().takeIf { it > 0L } ?: fallbackTotalBytes
                    val input = body.byteStream()
                    val headOut = ByteArrayOutputStream(RACE_HEAD_BYTES)
                    val buf = ByteArray(16 * 1024)
                    while (headOut.size() < RACE_HEAD_BYTES) {
                        if (winnerClaimed.get()) {
                            resultChannel.trySend(null)
                            return@launch
                        }
                        val toRead = minOf(buf.size, RACE_HEAD_BYTES - headOut.size())
                        val n = input.read(buf, 0, toRead)
                        if (n <= 0) break
                        headOut.write(buf, 0, n)
                    }
                    val head = headOut.toByteArray()
                    val validMagic = head.size >= 4 &&
                        head[0] == 0x50.toByte() &&
                        head[1] == 0x4B.toByte() &&
                        head[2] == 0x03.toByte() &&
                        head[3] == 0x04.toByte()
                    if (!validMagic) {
                        resultChannel.trySend(null)
                        return@launch
                    }
                    if (winnerClaimed.compareAndSet(false, true)) {
                        handedOff = true
                        val win = RaceWinner(
                            routeLabel = label,
                            url = url,
                            call = call,
                            response = response,
                            headBytes = head,
                            totalBytes = total,
                            raceStartMs = raceStartMs
                        )
                        // Immediately cancel all other racing calls so winner gets 100% bandwidth
                        activeCalls.forEach { other ->
                            if (other !== call) runCatching { other.cancel() }
                        }
                        resultChannel.trySend(win)
                    } else {
                        resultChannel.trySend(null)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    resultChannel.trySend(null)
                } finally {
                    if (!handedOff) {
                        runCatching { response?.close() }
                    }
                }
            }
        }

        var winner: RaceWinner? = null
        try {
            var received = 0
            val deadline = SystemClock.elapsedRealtime() + RACE_TIMEOUT_MS
            while (received < candidates.size) {
                val rem = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (rem <= 0L) break
                val item = withTimeoutOrNull(rem) { resultChannel.receive() } ?: break
                received++
                if (item != null) {
                    winner = item
                    break
                }
            }
        } finally {
            activeCalls.forEach { other ->
                if (winner == null || other !== winner.call) {
                    runCatching { other.cancel() }
                }
            }
            jobs.forEach { it.cancel() }
            resultChannel.close()
            while (true) {
                val leftover = resultChannel.tryReceive().getOrNull() ?: break
                if (leftover !== winner) {
                    runCatching { leftover.response.close() }
                    runCatching { leftover.call.cancel() }
                }
            }
        }

        winner ?: throw SocketTimeoutException("所有加速线路均未在规定时间内响应")
    }

    private suspend fun finishWinnerStream(
        winner: RaceWinner,
        tmpFile: File,
        allowSlowFailover: Boolean,
        onProgress: (DownloadProgress) -> Unit
    ) {
        winner.response.use { resp ->
            val body = resp.body ?: throw IllegalStateException("安装包响应为空")
            val expectedLen = body.contentLength()
            val total = expectedLen.takeIf { it > 0L } ?: winner.totalBytes
            var readTotal = winner.headBytes.size.toLong()
            val streamStartMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L

            suspend fun emit(force: Boolean) {
                val nowMs = SystemClock.elapsedRealtime()
                if (!force && nowMs - lastEmitMs < 140L) return
                lastEmitMs = nowMs
                val elapsedMs = (nowMs - winner.raceStartMs).coerceAtLeast(120L)
                val speed = (readTotal * 1000L) / elapsedMs
                val pct = if (total > 0L) ((readTotal * 100L) / total).toInt().coerceIn(1, 99) else 0
                withContext(Dispatchers.Main) {
                    onProgress(
                        DownloadProgress(
                            percent = pct,
                            downloadedBytes = readTotal,
                            totalBytes = total,
                            speedBytesPerSec = speed,
                            routeLabel = winner.routeLabel,
                            statusMessage = "已命中极速线路 ${winner.routeLabel}，正在高速下载…"
                        )
                    )
                }
            }

            try {
                tmpFile.outputStream().use { output ->
                    output.write(winner.headBytes)
                    emit(force = true)

                    val input = body.byteStream()
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        readTotal += n
                        if (readTotal > MAX_VALID_APK_BYTES) {
                            throw IllegalStateException("安装包体积异常超过上限")
                        }
                        output.write(buf, 0, n)

                        val elapsedSinceWin = SystemClock.elapsedRealtime() - streamStartMs
                        if (allowSlowFailover && elapsedSinceWin > STALL_CHECK_DELAY_MS) {
                            val postWinBytes = (readTotal - winner.headBytes.size).coerceAtLeast(0L)
                            val postWinSpeed = (postWinBytes * 1000L) / elapsedSinceWin
                            if (postWinSpeed < STALL_MIN_BYTES_PER_SEC && (total <= 0L || readTotal < total * 85 / 100)) {
                                throw IOException("线路中途降速 (${postWinSpeed / 1024}KB/s)，切换备用线路")
                            }
                        }
                        emit(force = false)
                    }
                    output.flush()
                }
            } catch (ce: CancellationException) {
                runCatching { winner.call.cancel() }
                throw ce
            }

            val verifyExpectedSize = when {
                expectedLen > 0L -> expectedLen
                winner.totalBytes > 0L -> winner.totalBytes
                else -> 0L
            }
            if (verifyExpectedSize > 0L && readTotal != verifyExpectedSize) {
                throw IOException("安装包下载不完整（$readTotal / $verifyExpectedSize 字节）")
            }
            verifyApkIntegrity(tmpFile, expectedSizeBytes = verifyExpectedSize)
        }
    }

    internal fun isCachedApkReusable(
        apkFile: File,
        expectedSizeBytes: Long,
        minBytes: Long = MIN_VALID_APK_BYTES
    ): Boolean {
        if (!apkFile.exists()) return false
        return runCatching {
            verifyApkIntegrity(apkFile, expectedSizeBytes = expectedSizeBytes, minBytes = minBytes)
        }.isSuccess
    }

    internal fun verifyApkIntegrity(
        file: File,
        expectedSizeBytes: Long = 0L,
        minBytes: Long = MIN_VALID_APK_BYTES
    ) {
        val len = file.length()
        if (!file.exists() || len < minBytes) {
            throw IOException("安装包体积过小，可能已损坏")
        }
        if (expectedSizeBytes > 0L && len != expectedSizeBytes) {
            throw IOException("安装包大小校验不匹配（$len / $expectedSizeBytes 字节）")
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
                throw IOException("安装包头校验失败，文件可能已损坏")
            }
        }
        try {
            ZipFile(file).use { zf ->
                if (zf.getEntry("AndroidManifest.xml") == null) {
                    throw IOException("安装包缺少 AndroidManifest.xml，文件可能已损坏")
                }
            }
        } catch (ioe: IOException) {
            throw ioe
        } catch (t: Throwable) {
            throw IOException("安装包 ZIP 结构校验失败，文件可能已截断", t)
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
